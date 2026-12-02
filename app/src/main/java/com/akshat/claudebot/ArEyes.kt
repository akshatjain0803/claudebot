package com.akshat.claudebot

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import android.view.Surface
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * "AR eyes": the phone's REAR camera through Google ARCore.
 *
 *  - Motion tracking: where the robot is (cm) and which way it faces, from the camera itself.
 *    This is the real map position - no wheel guessing.
 *  - Depth: a distance for (almost) every pixel, ~10 times a second. Anything sticking up from the floor
 *    becomes an obstacle cell (5 cm) in a small memory map, so the robot also remembers a wall that has
 *    gone out of view beside it (that's what it scraped before).
 *  - The camera picture is passed on to everything else (person detector, QR markers, live view, photos for Claude).
 *
 * Everything runs on one background thread with a hidden OpenGL context (ARCore needs one, we never draw).
 */
class ArEyes(
    private val activity: Activity,
    private val camera: CameraSnap,
    private val onState: (String) -> Unit,
) {
    @Volatile var state = "off"          // off / checking / installing / unsupported / starting / tracking / lost / error ...
        private set
    val running: Boolean get() = thread != null
    val tracking: Boolean get() = state == "tracking"

    // ---- pose in AR map coordinates (cm; x = east-ish, y = north-ish; yaw CCW, radians)
    @Volatile var px = 0.0; private set
    @Volatile var py = 0.0; private set
    @Volatile var yaw = 0.0; private set
    @Volatile var poseAt = 0L; private set
    @Volatile var hfovRad = Math.toRadians(65.0); private set
    @Volatile var camHeightCm = -1; private set          // camera above the floor
    @Volatile var depthSupported = false; private set

    // ---- what the depth sees (cm, -1 = nothing); robot-centred, from the camera position
    @Volatile var aheadCm = -1; private set            // nearest thing in the robot's own path
    @Volatile var leftGapCm = -1; private set          // gap between the robot's side and the nearest thing (also remembered, out of view)
    @Volatile var rightGapCm = -1; private set
    @Volatile var depthAt = 0L; private set
    val depthFresh: Boolean get() = tracking && SystemClock.elapsedRealtime() - depthAt < 700

    private companion object {
        const val CELL = 5.0                 // cm
        const val CAM_LEFT = 6.0             // the phone lies landscape: its camera sits ~6 cm left of the robot's centre line
        const val HALF_W = 16.0              // half the robot's width incl. wires + a little margin (cm)
        const val MIN_H = 0.04               // m above the floor = obstacle (doormat edges / tile joints are lower)
        const val KEEP_FAR = 400.0           // forget cells further than this (cm)
        const val SELF_F = 24.0              // the robot's own body reaches this far in front of the camera (cm)
    }

    private class Cell(var hits: Int, var seen: Long, var sent: Boolean = false)
    private val grid = HashMap<Long, Cell>()
    private fun key(ix: Int, iy: Int): Long = (ix.toLong() shl 32) xor (iy.toLong() and 0xffffffffL)
    private fun kx(k: Long) = (k shr 32).toInt()
    private fun ky(k: Long) = k.toInt()

    @Volatile private var thread: Thread? = null
    @Volatile private var stopFlag = false
    @Volatile var latest: Bitmap? = null; private set
    @Volatile private var latestAt = 0L
    @Volatile private var depthPreview: Bitmap? = null
    @Volatile private var upside = false
    @Volatile var blind = false; private set     // the view is filled by something too close to measure
    private var lastGoodMidAt = 0L
    private var jumpFrames = 0
    @Volatile private var selfClear = true      // first depth frame: start with a clean memory

    private fun set(s: String) { if (s != state) { state = s; onState(s) } }

    /** Is ARCore installed / installable? Call again from onResume after an install prompt. */
    fun start(): Boolean {
        if (running) return true
        set("checking")
        val a = try { ArCoreApk.getInstance().checkAvailability(activity) } catch (e: Throwable) { set("error: ${e.message}"); return false }
        if (a.isTransient) { set("checking"); return false }          // ask again in a moment
        if (!a.isSupported) { set("unsupported"); return false }
        try {
            when (ArCoreApk.getInstance().requestInstall(activity, true)) {
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { set("installing"); return false }   // Play Store opens; retried in onResume
                else -> {}
            }
        } catch (e: Throwable) { set("error: ${e.message}"); return false }
        stopFlag = false
        set("starting")
        thread = Thread({ runLoop() }, "ar-eyes").also { it.start() }
        return true
    }

    fun stop() {
        stopFlag = true
        thread?.join(1500)
        thread = null
        set("off")
    }

    /** Newest camera picture (upright), for photos. */
    fun snapshot(): Bitmap? = latest?.takeIf { SystemClock.elapsedRealtime() - latestAt < 2000 }

    // ------------------------------------------------------------------ the loop

    private fun runLoop() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var session: Session? = null
        try {
            val ver = IntArray(2)
            EGL14.eglInitialize(dpy, ver, 0, ver, 1)
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
            val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            val s = Session(activity)
            session = s
            // smallest CPU picture that is at least 640 wide: plenty for the detectors, cheap to convert
            val configs = s.getSupportedCameraConfigs(CameraConfigFilter(s).setFacingDirection(CameraConfig.FacingDirection.BACK))
            configs.filter { it.imageSize.width >= 640 }.minByOrNull { it.imageSize.width }?.let { s.cameraConfig = it }
            val cfg = Config(s)
            depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            if (depthSupported) cfg.depthMode = Config.DepthMode.AUTOMATIC
            cfg.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
            cfg.lightEstimationMode = Config.LightEstimationMode.DISABLED
            cfg.updateMode = Config.UpdateMode.BLOCKING
            cfg.focusMode = Config.FocusMode.FIXED
            s.configure(cfg)
            s.setCameraTextureName(tex[0])
            s.setDisplayGeometry(Surface.ROTATION_90, 1920, 1080)
            s.resume()
            set("lost")

            var frameNo = 0
            var lastPlaneCheck = 0L
            var floorY = Double.NaN
            while (!stopFlag) {
                val frame = try { s.update() } catch (e: Throwable) { Thread.sleep(100); continue }
                frameNo++
                val cam = frame.camera
                val now = SystemClock.elapsedRealtime()
                if (cam.trackingState != TrackingState.TRACKING) {
                    set("lost")
                } else {
                    set("tracking")
                    val pose = cam.pose
                    val z = pose.zAxis
                    val fx = -z[0].toDouble(); val fz = -z[2].toDouble()       // camera looks down -Z
                    px = pose.tx() * 100.0; py = -pose.tz() * 100.0
                    yaw = atan2(-fz, fx)
                    poseAt = now
                    val intr = cam.imageIntrinsics
                    val dims = intr.imageDimensions
                    hfovRad = 2 * atan(dims[0] / 2.0 / intr.focalLength[0])

                    // floor height: the lowest flat surface ARCore found under the camera, else the most common low level
                    if (now - lastPlaneCheck > 700) {
                        lastPlaneCheck = now
                        val camY = pose.ty()
                        s.getAllTrackables(Plane::class.java)
                            .filter { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null &&
                                it.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                                it.centerPose.ty() < camY - 0.05f && it.centerPose.ty() > camY - 0.45f }
                            .maxByOrNull { it.extentX * it.extentZ }          // the floor is the biggest flat surface (not the lowest: shiny tiles fake lower ones)
                            ?.let { p -> val fy = p.centerPose.ty().toDouble()
                                if (floorY.isNaN()) floorY = fy else if (abs(fy - floorY) < 0.04) floorY = floorY * 0.7 + fy * 0.3 }
                    }
                    // depth ~10 times a second
                    if (depthSupported && frameNo % 3 == 0) {
                        try {
                            val d = frame.acquireDepthImage16Bits()
                            try { floorY = processDepth(d, pose, intr.focalLength, intr.principalPoint, dims, floorY, now) } finally { d.close() }
                        } catch (_: NotYetAvailableException) {
                        } catch (_: Throwable) {}
                    }
                }
                // camera picture for the detectors / live view / photos
                if (camera.wantsFrame() || now - latestAt > 500) {
                    try {
                        val img = frame.acquireCameraImage()
                        try {
                            upside = cam.pose.yAxis[1] < 0                   // phone mounted the other way round
                            val bmp = yuvToBitmap(img, upside)
                            latest = bmp; latestAt = now
                            camera.feed(bmp)
                        } finally { img.close() }
                    } catch (_: NotYetAvailableException) {
                    } catch (_: Throwable) {}
                }
            }
        } catch (e: Throwable) {
            set("error: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            try { session?.pause() } catch (_: Throwable) {}
            try { session?.close() } catch (_: Throwable) {}
            try { EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) } catch (_: Throwable) {}
            if (!state.startsWith("error")) set("off")
            thread = null
        }
    }

    // ------------------------------------------------------------------ depth -> obstacle cells

    /** Returns the (possibly updated) floor height. */
    private fun processDepth(img: Image, pose: Pose, focal: FloatArray, pp: FloatArray, dims: IntArray, floorIn: Double, now: Long): Double {
        val w = img.width; val h = img.height
        val plane = img.planes[0]
        val buf = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val row = plane.rowStride
        val sx = w.toDouble() / dims[0]; val sy = h.toDouble() / dims[1]
        val fxp = focal[0] * sx; val fyp = focal[1] * sy
        val cxp = pp[0] * sx; val cyp = pp[1] * sy
        val camY = pose.ty().toDouble()
        val camPx = pose.tx() * 100.0; val camPy = -pose.tz() * 100.0

        // floor fallback: the most common height of points below the camera (1 cm bins)
        var floor = floorIn
        // blind spot: something right in front of the lens (< ~20 cm) gives NO depth at all. If the middle of the
        // view is mostly empty, treat it as "very close" instead of "clear" (a door/cupboard filling the view).
        var mid = 0; var midOk = 0
        for (vv in h / 3 until h step 3) for (uu in w / 3 until 2 * w / 3 step 3) {
            mid++
            if ((buf.getShort(vv * row + uu * 2).toInt() and 0xffff) in 1..4000) midOk++
        }
        // only when the view WENT blank (depth was fine a moment ago): right after start-up ARCore has no depth yet
        val blankNow = mid > 0 && midOk < mid * 0.15
        if (!blankNow) lastGoodMidAt = now
        blind = blankNow && lastGoodMidAt > 0 && now - lastGoodMidAt < 6000
        val pts = ArrayList<FloatArray>(1200)
        val hist = IntArray(60)
        val v3 = FloatArray(3)
        var v = 0
        while (v < h) {
            var u = 0
            while (u < w) {
                val mm = buf.getShort(v * row + u * 2).toInt() and 0xffff
                if (mm in 120..3000) {
                    val d = mm / 1000f
                    v3[0] = ((u - cxp) / fxp * d).toFloat(); v3[1] = (-(v - cyp) / fyp * d).toFloat(); v3[2] = -d
                    val wp = pose.transformPoint(v3)
                    pts.add(wp)
                    val below = ((camY - wp[1]) * 100).toInt()
                    if (below in 3 until 60 && d < 1.5f) hist[below]++
                }
                u += 2
            }
            v += 2
        }
        // the floor is the most common level below the camera (it fills the lower half of the view).
        // Re-checked on EVERY depth frame, so ARCore's slow up/down drift can't walk the floor estimate away.
        val best = (6 until 45).maxByOrNull { hist[it] + (hist.getOrElse(it - 1) { 0 } + hist.getOrElse(it + 1) { 0 }) / 2 } ?: 0
        if (hist[best] > 15) {
            val hf = camY - best / 100.0
            // a big jump must repeat for a few frames (one odd frame - a reflection, a rug - doesn't move the floor)
            floor = when {
                floor.isNaN() -> hf
                abs(floor - hf) <= 0.04 -> { jumpFrames = 0; floor * 0.8 + hf * 0.2 }
                ++jumpFrames >= 4 -> { jumpFrames = 0; hf }
                else -> floor
            }
        }
        if (!floor.isNaN() && (camY - floor < 0.05 || camY - floor > 0.45)) floor = Double.NaN   // impossible for this robot: wait for a better look
        if (floor.isNaN()) return floor
        val hNow = ((camY - floor) * 100).toInt()
        if (selfClear) { selfClear = false; synchronized(grid) { grid.clear() } }   // lifted / put down: old cells are wrong
        camHeightCm = hNow

        // points standing up from the floor (and not higher than the robot) -> obstacle cells
        val top = camY + 0.10
        val hitNow = HashSet<Long>()
        val cy0 = cos(yaw); val sy0 = sin(yaw)
        for (p in pts) {
            val hgt = p[1] - floor
            if (hgt < MIN_H || p[1] > top) continue
            val mx = p[0] * 100.0; val my = -p[2] * 100.0
            // the robot's own front (ultrasonic head, IR boards, wires) sits right under the camera: not an obstacle
            val f = (mx - camPx) * cy0 + (my - camPy) * sy0
            val l = -(mx - camPx) * sy0 + (my - camPy) * cy0 + CAM_LEFT
            if (f < SELF_F && abs(l) < HALF_W + 4) continue
            hitNow.add(key(Math.floorDiv(mx.toInt(), CELL.toInt()), Math.floorDiv(my.toInt(), CELL.toInt())))
        }
        val inv = pose.inverse()
        synchronized(grid) {
            for (k in hitNow) {
                val c = grid[k]
                if (c == null) grid[k] = Cell(1, now) else { c.hits = min(c.hits + 1, 6); c.seen = now }
            }
            // clear cells that are in view now but the camera sees past them (things that moved: chairs, bags, people)
            val it = grid.entries.iterator()
            while (it.hasNext()) {
                val (k, c) = it.next()
                val cx = (kx(k) + 0.5) * CELL; val cy = (ky(k) + 0.5) * CELL
                val dist = hypot(cx - camPx, cy - camPy)
                if (dist > KEEP_FAR || now - c.seen > 15_000) { it.remove(); continue }   // not seen again for 15 s: forget
                if (k in hitNow) continue
                v3[0] = (cx / 100).toFloat(); v3[1] = (floor + 0.08).toFloat(); v3[2] = (-cy / 100).toFloat()
                val cp = inv.transformPoint(v3)
                if (cp[2] > -0.15f) continue                                   // behind / beside the camera
                val uu = (fxp * cp[0] / -cp[2] + cxp).toInt(); val vv = (cyp - fyp * cp[1] / -cp[2]).toInt()
                if (uu !in 0 until w || vv !in 0 until h) continue
                val mm = buf.getShort(vv * row + uu * 2).toInt() and 0xffff
                if (mm > 0 && mm / 1000.0 > -cp[2] + 0.15) {
                    c.hits -= 2
                    if (c.hits <= 0) it.remove()
                }
            }
        }
        measure(now)
        depthAt = now
        if (camera.live) depthPreview = renderDepth(buf, row, w, h)
        return floor
    }

    /** Robot-centred distances from the memory map. */
    private fun measure(now: Long) {
        val c = cos(yaw); val s = sin(yaw)
        var ahead = Double.MAX_VALUE; var lg = Double.MAX_VALUE; var rg = Double.MAX_VALUE
        synchronized(grid) {
            for ((k, cell) in grid) {
                if (cell.hits < 2) continue
                val dx = (kx(k) + 0.5) * CELL - px; val dy = (ky(k) + 0.5) * CELL - py
                val f = dx * c + dy * s; val l = -dx * s + dy * c + CAM_LEFT
                if (abs(l) < HALF_W && f > -5 && f < ahead) ahead = f
                if (f in -28.0..12.0) {                         // beside the body (camera sits near the front)
                    if (l > 0) lg = min(lg, l - HALF_W) else rg = min(rg, -l - HALF_W)
                }
            }
        }
        aheadCm = if (ahead == Double.MAX_VALUE) -1 else max(0.0, ahead).toInt()
        leftGapCm = if (lg == Double.MAX_VALUE) -1 else max(0.0, lg).toInt()
        rightGapCm = if (rg == Double.MAX_VALUE) -1 else max(0.0, rg).toInt()
    }

    /** How far the robot could drive in a direction (degrees, + = left) before hitting a remembered cell; -1 = nothing known. */
    fun clearance(relDeg: Double, maxCm: Double = 250.0): Int {
        val a = yaw + Math.toRadians(relDeg)
        val c = cos(a); val s = sin(a)
        var best = Double.MAX_VALUE
        synchronized(grid) {
            for ((k, cell) in grid) {
                if (cell.hits < 2) continue
                val dx = (kx(k) + 0.5) * CELL - px; val dy = (ky(k) + 0.5) * CELL - py
                val f = dx * c + dy * s; val l = -dx * s + dy * c + CAM_LEFT
                if (f > 0 && f < maxCm && abs(l) < HALF_W && f < best) best = f
            }
        }
        return if (best == Double.MAX_VALUE) -1 else best.toInt()
    }

    /** Obstacle cells confirmed since the last call (AR map cm), for the laptop's house map. */
    fun takeNewCells(limit: Int = 200): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        synchronized(grid) {
            for ((k, cell) in grid) {
                if (cell.sent || cell.hits < 3) continue
                cell.sent = true
                out.add(Pair((kx(k) + 0.5) * CELL, (ky(k) + 0.5) * CELL))
                if (out.size >= limit) break
            }
        }
        return out
    }

    fun clearMemory() = synchronized(grid) { grid.clear() }

    // ------------------------------------------------------------------ pictures

    private fun yuvToBitmap(img: Image, flip180: Boolean): Bitmap {
        val w = img.width; val h = img.height
        val yp = img.planes[0]; val up = img.planes[1]; val vp = img.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        val yRow = yp.rowStride; val yPix = yp.pixelStride
        val uvRow = up.rowStride; val uvPix = up.pixelStride
        val out = IntArray(w * h)
        for (j in 0 until h) {
            val yo = j * yRow
            val uvo = (j shr 1) * uvRow
            for (i in 0 until w) {
                val yy = yb.get(yo + i * yPix).toInt() and 0xff
                val uvi = uvo + (i shr 1) * uvPix
                val uu = (ub.get(uvi).toInt() and 0xff) - 128
                val vv = (vb.get(uvi).toInt() and 0xff) - 128
                var r = yy + ((1436 * vv) shr 10)
                var g = yy - ((352 * uu + 731 * vv) shr 10)
                var b = yy + ((1815 * uu) shr 10)
                r = r.coerceIn(0, 255); g = g.coerceIn(0, 255); b = b.coerceIn(0, 255)
                val idx = if (flip180) (h - 1 - j) * w + (w - 1 - i) else j * w + i
                out[idx] = -0x1000000 or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun renderDepth(buf: java.nio.ByteBuffer, row: Int, w: Int, h: Int): Bitmap {
        val out = IntArray(w * h)
        val flip = upside
        for (j in 0 until h) for (i in 0 until w) {
            val mm = buf.getShort(j * row + i * 2).toInt() and 0xffff
            val col = if (mm == 0) Color.BLACK else {
                val t = (min(mm, 3000) / 3000f)            // near = red, far = blue
                Color.rgb((255 * (1 - t)).toInt(), (120 * (1 - abs(t - 0.5f) * 2)).toInt(), (255 * t).toInt())
            }
            out[if (flip) (h - 1 - j) * w + (w - 1 - i) else j * w + i] = col
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private val paint = Paint().apply { color = Color.WHITE; textSize = 26f; isAntiAlias = true; setShadowLayer(3f, 1f, 1f, Color.BLACK) }

    /** Live view picture: camera + a small depth map in the corner + what the robot thinks is ahead. */
    fun overlay(src: Bitmap): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(out)
        val dp = depthPreview
        if (dp != null) {
            val dw = out.width / 3; val dh = dw * dp.height / dp.width
            cv.drawBitmap(dp, null, Rect(out.width - dw - 6, out.height - dh - 6, out.width - 6, out.height - 6), null)
        }
        fun cm(v: Int) = if (v < 0) "clear" else "$v cm"
        val txt = if (!tracking) "AR: $state" else "ahead ${cm(aheadCm)}  L ${cm(leftGapCm)}  R ${cm(rightGapCm)}" +
            (if (camHeightCm > 0) "  cam ${camHeightCm}cm" else "")
        cv.drawText(txt, 10f, 34f, paint)
        return out
    }
}
