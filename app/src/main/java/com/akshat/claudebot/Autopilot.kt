package com.akshat.claudebot

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * The robot's "spinal cord": fast movement modes that run on the phone, in parallel with Claude.
 *
 *  follow - sees people with an on-device detector (MediaPipe, ~8 fps) and drives after the nearest one,
 *           continuously. Waits when the person is close, carries on when they walk away,
 *           searches by turning when they're lost. Runs until told to stop.
 *  roam   - explores continuously. The head sweeps left/ahead/right while driving; it steers away from
 *           close sides, and when blocked it stops, scans 5 directions and takes the widest one.
 *           It remembers its recent moves and backs out the way it came when it's stuck.
 *
 * While moving it keeps a rough position estimate (dead reckoning from wheel commands) and reports
 * what the distance sensor hits, so the laptop can draw a map of the house.
 */
class Autopilot(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val camera: CameraSnap,
    private val drive: (String) -> Boolean,                  // send a firmware command over Bluetooth
    private val onEvent: (state: String, detail: String) -> Unit,
    private val onFace: (String) -> Unit,
    private val onMap: (JSONObject) -> Unit,                 // pose + new obstacle points, ~1/s
    private val heading: Heading,                            // phone gyroscope: which way we face
    private val onMirrorLearned: (Boolean) -> Unit = {},     // camera left/right worked out by itself
    private val onSetting: (String, Float) -> Unit = { _, _ -> },   // learned calibration to save
) {
    /** Camera bumpers (free floor left/centre/right) + automatic mirror detection. */
    val vision = Vision { m -> flip = m; onMirrorLearned(m) }

    private var yaw0 = 0.0                                   // gyro yaw that means theta = 0
    private var yawSet = false
    val usingGyro: Boolean get() = heading.available && heading.fresh

    @Volatile var mode = "off"
        private set

    private companion object {
        const val MAX_FWD = 75          // roam: the sensor can't keep up above this
        const val FOLLOW_STOP_CM = 28   // follow until this close to the legs
        const val UNKNOWN_CM = 100      // what a "no echo" scan direction counts as
    }

    // settings (persisted by BodyController)
    var flip = false            // camera image mirrored (learned automatically by Vision; dashboard can override)
        set(v) { field = v; vision.mirror = v }
    var speed = 65              // cruise wheel speed %
    var maxPower = 80           // never drive a wheel harder than this (no capacitor on the 5 V rail yet)
    var cmPerSecPerPct = 0.5f   // forward speed: cm/s per wheel-% (W60,60 ~ 30 cm/s)
    var degPerSecPerPct = 2.1f  // spin rate: deg/s per wheel-% (W60,-60 ~ 126 deg/s)

    /** Claude can nudge exploration: "left", "right", "straight", "back". Used at the next decision. */
    @Volatile var hint: String? = null

    // ---- eyes
    /** bearing = direction to the person in map/gyro terms (radians, CCW+), so we can still steer to them
     *  while turning or when a few frames miss them. */
    private data class Target(val cx: Float, val h: Float, val at: Long, val bearing: Double)
    private val HFOV: Double get() = eyes?.takeIf { it.running }?.hfovRad ?: Math.toRadians(68.0)   // camera horizontal field of view

    /** AR eyes (rear camera + ARCore): real position and depth. Null / not tracking = old ways (gyro + wheels). */
    @Volatile var eyes: ArEyes? = null
    private var arAligned = false
    private var arC = 1.0; private var arS = 0.0; private var arTx = 0.0; private var arTy = 0.0; private var arDth = 0.0
    private fun arToMap(ax: Double, ay: Double) = Pair(arC * ax - arS * ay + arTx, arS * ax + arC * ay + arTy)
    private fun eyesFresh(): Boolean = eyes?.depthFresh == true
    /** Depth distance ahead. A blank view counts as "very close" only if the ultrasonic doesn't clearly see open space
     *  (glossy tiles / white walls also give blank depth). */
    private fun depthAhead(now: Long): Int {
        val e = eyes ?: return -1
        if (e.blind && !(aheadFresh(now) && ahead > 50)) return 10
        return e.aheadCm
    }
    private var frameNo = 0
    @Volatile private var target: Target? = null
    @Volatile var peopleSeen = 0
        private set
    private var detector: ObjectDetector? = null
    private var detectorError: String? = null

    // ---- body senses (firmware v2.6: "T <ahead> <left> <right> <floorL><floorR>")
    @Volatile private var ahead = -1
    @Volatile private var aheadAt = 0L                    // when the last "T" telemetry arrived
    @Volatile private var leftCm = -1
    @Volatile private var rightCm = -1
    @Volatile private var bump: String? = null           // "edge" / "obstacle" / "side L" / "side R"
    @Volatile private var scanWaiter: CompletableDeferred<String>? = null
    @Volatile private var distWaiter: CompletableDeferred<String>? = null

    // ---- home: a printed QR code ("CLAUDEBOT-HOME") stuck at the robot's home spot, at camera height
    var homeX = 0.0
    var homeY = 0.0
    var homeSet = false
    private data class Marker(val bearing: Double, val distCm: Double, val cx: Float, val at: Long)
    @Volatile private var marker: Marker? = null
    private val qrScanner by lazy {
        BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
    }
    var markerSizeCm = 15.0     // printed QR side length

    // ---- position estimate (cm, radians; theta 0 = the way it faced when the map started)
    var x = 0.0
        private set
    var y = 0.0
        private set
    var theta = 0.0
        private set
    private var curL = 0
    private var curR = 0
    private var curSince = SystemClock.elapsedRealtime()
    private var lastIntegrate = SystemClock.elapsedRealtime()
    private val hits = JSONArray()
    private var lastMapSent = 0L

    // ---- recent moves, for backing out when stuck
    private data class Seg(val l: Int, val r: Int, val ms: Long)
    private val history = ArrayDeque<Seg>()

    private var job: Job? = null
    private var odoJob: Job? = null

    fun start(newMode: String) {
        if (newMode == mode) return
        stop(silent = true)
        if (newMode !in listOf("follow", "roam", "home", "calibrate")) return
        if (!ensureDetector() && newMode == "follow") {
            onEvent("error", "person detector unavailable: $detectorError")
            return
        }
        mode = newMode
        target = null
        // Head sweep only while roaming. Following steers by the camera, so the ultrasonic head stays
        // pointed ahead, where the walls are (a sweeping head missed walls and made the robot shake).
        drive(if (newMode == "roam" || newMode == "home") "Q1" else "Q0")
        sweeping = newMode == "roam" || newMode == "home"; sweepChangedAt = SystemClock.elapsedRealtime()
        camera.addConsumer("autopilot", 10) { bmp ->
            val th = theta
            try { vision.process(bmp, th) } catch (_: Throwable) {}
            frameNo++
            if (mode == "follow" || frameNo % 3 == 0) detect(bmp, th)     // people: every frame when following
            if (mode == "home" || frameNo % 3 == 0) findMarkers(bmp, th)    // QR codes: home + keep-out doors
        }
        if (odoJob == null) odoJob = scope.launch { odometryLoop() }
        job = scope.launch {
            when (newMode) {
                "follow" -> followLoop()
                "roam" -> roamLoop()
                "home" -> homeLoop()
                "calibrate" -> calibrateLoop()
            }
        }
        onEvent("started", newMode)
    }

    fun stop(silent: Boolean = false) {
        val was = mode
        job?.cancel()
        job = null
        camera.removeConsumer("autopilot")
        if (was != "off") {
            drive("W0,0"); setCurrent(0, 0); lastCmd = ""
            mode = "off"
            if (!silent) onEvent("stopped", was)
        }
    }

    /** Continue from where the laptop's saved map says we are (after an app restart). */
    fun restorePose(px: Double, py: Double, thetaDeg: Double) {
        x = px; y = py; theta = Math.toRadians(thetaDeg)
        arAligned = false
        yawSet = false                                         // re-anchor the gyro at the next reading
    }

    fun resetMap() {
        x = 0.0; y = 0.0; theta = 0.0
        yawSet = false
        arAligned = false
        eyes?.clearMemory()
        synchronized(hits) { while (hits.length() > 0) hits.remove(0) }
        history.clear()
    }

    /** Lines from the robot. Returns true if the autopilot consumed it (don't bother Claude). */
    fun onRobotLine(line: String): Boolean {
        when {
            line.startsWith("T ") -> {
                val p = line.split(" ")
                ahead = p.getOrNull(1)?.toIntOrNull() ?: -1
                aheadAt = SystemClock.elapsedRealtime()
                if (p.size >= 5) {                                // v2.6+: T <ahead> <left> <right> <floor>
                    leftCm = p.getOrNull(2)?.toIntOrNull() ?: -1
                    rightCm = p.getOrNull(3)?.toIntOrNull() ?: -1
                } else { leftCm = -1; rightCm = -1 }             // older firmware: "T <ahead> <floor>" - no side readings
                // corner bumper mode: the floor flags become "this corner is clear" (1) / "something near" (0)
                val f = p.lastOrNull() ?: ""
                if (bumperMode && f.length == 2) { cornerL = f[0] == '0'; cornerR = f[1] == '0' } else { cornerL = false; cornerR = false }
                if (cornerL || cornerR) cornerTicks++ else cornerTicks = 0
                // the firmware repeats its latest side readings in every reply: only map NEW readings
                if (ahead != lastRawA || curL != 0 || curR != 0) addHit(ahead, 0.0)
                if (leftCm != lastRawL) addHit(leftCm, 45.0)
                if (rightCm != lastRawR) addHit(rightCm, -45.0)
                lastRawA = ahead; lastRawL = leftCm; lastRawR = rightCm
                aheadLog.addLast(Pair(SystemClock.elapsedRealtime(), ahead))
                while (aheadLog.size > 30) aheadLog.removeFirst()
                return true
            }
            line.startsWith("SCAN") && scanWaiter != null -> { scanWaiter?.complete(line); return true }
            line.startsWith("DIST") && distWaiter != null -> { distWaiter?.complete(line); return true }
            mode == "off" -> return false
            line.startsWith("STOP") -> {
                setCurrent(0, 0)
                lastCmd = ""                                      // the robot stopped: the next command must really be sent
                Regex("""obstacle (\d+)cm""").find(line)?.let { m ->
                    ahead = m.groupValues[1].toInt(); aheadAt = SystemClock.elapsedRealtime()
                }
                bump = when {
                    "edge" in line -> "edge"
                    "side L" in line -> "side L"
                    "side R" in line -> "side R"
                    else -> "obstacle"
                }
                return true
            }
            line.startsWith("DONE drive") -> { setCurrent(0, 0); return true }
            line.startsWith("ERR") || line.startsWith("OK Q") -> return true
        }
        return false
    }

    // ------------------------------------------------------------------ position + map

    // ---- where I've already been (30 cm cells) - roam prefers places it hasn't explored yet
    private val visited = HashMap<Long, Int>()
    private var lastCell = Long.MIN_VALUE
    private fun cellKey(px: Double, py: Double): Long =
        (Math.floorDiv(px.toLong(), 30L) shl 32) xor (Math.floorDiv(py.toLong(), 30L) and 0xffffffffL)
    private fun markVisited() {
        val k = cellKey(x, y)
        if (k != lastCell) { lastCell = k; visited[k] = (visited[k] ?: 0) + 1 }
    }
    /** How explored the area is in this direction (0 = never been there). headingDeg is relative to where I face. */
    private fun explored(headingDeg: Double): Int {
        val a = theta + Math.toRadians(headingDeg)
        var n = 0
        for (r in intArrayOf(60, 120, 180, 240)) n += visited[cellKey(x + r * cos(a), y + r * sin(a))] ?: 0
        return n
    }

    private fun setCurrent(l: Int, r: Int) {
        integrate()
        val now = SystemClock.elapsedRealtime()
        if (curL != 0 || curR != 0) {
            history.addLast(Seg(curL, curR, now - curSince))
            while (history.size > 60) history.removeFirst()
        }
        curL = l; curR = r; curSince = now
    }

    private fun integrate() {
        val now = SystemClock.elapsedRealtime()
        val dt = (now - lastIntegrate) / 1000.0
        lastIntegrate = now
        val e = eyes
        if (e != null && e.tracking && now - e.poseAt < 500) {
            // the camera knows where we are: use it (aligned once to the map we already have)
            if (!arAligned) {
                arDth = theta - e.yaw; arC = cos(arDth); arS = sin(arDth)
                arTx = x - (arC * e.px - arS * e.py); arTy = y - (arS * e.px + arC * e.py)
                arAligned = true
            }
            val (mx, my) = arToMap(e.px, e.py)
            x = mx; y = my; theta = wrap(e.yaw + arDth)
            yawSet = false                                     // when AR drops out, the gyro re-anchors here
            return
        }
        arAligned = false
        if (usingGyro) {
            if (!yawSet) { yaw0 = heading.yaw - theta; yawSet = true }
            theta = heading.yaw - yaw0                         // real heading from the gyroscope
        }
        if (curL == 0 && curR == 0) return
        val v = (curL + curR) / 2.0 * cmPerSecPerPct
        if (!usingGyro) theta += Math.toRadians((curR - curL) / 2.0 * degPerSecPerPct) * dt
        x += v * dt * cos(theta)
        y += v * dt * sin(theta)
    }

    private fun addHit(d: Int, headDeg: Double) {
        if (d < 5 || d > 250) return
        val a = theta + Math.toRadians(headDeg)
        val r = d + 6.0                                   // sensor sits ~6 cm in front of the centre
        synchronized(hits) {
            if (hits.length() < 400) hits.put(JSONArray().put((x + r * cos(a)).toInt()).put((y + r * sin(a)).toInt()))
        }
    }

    // ---- straight-line trim: one wheel is a bit faster. Learned from the gyro while driving "straight".
    var trim = 0f                                        // + = slow the left wheel / speed up the right
    private var straightSince = 0L
    private var straightDir = 0
    private var trimTheta = 0.0
    private var trimSavedAt = 0L
    private var trimDirty = false
    // ---- manual driving from the dashboard: hold the heading when going straight
    private var holding = false
    private var holdHeading = 0.0
    // ---- stall detection (pushing against something the sensors missed)
    private var lastRawA = -2; private var lastRawL = -2; private var lastRawR = -2
    private val aheadLog = ArrayDeque<Pair<Long, Int>>()
    private var fwdSince = 0L
    private var fwdTheta = 0.0

    private fun learnTrimAndStall(now: Long) {
        if (straightDir != 0 && usingGyro && now - straightSince > 600) {
            val rate = wrap(theta - trimTheta) / 0.1                // rad/s over the last tick
            if (abs(rate) < 1.0) {
                trim = (trim - (rate * straightDir * 0.03).toFloat()).coerceIn(-0.3f, 0.3f)
                trimDirty = true
            }
        }
        trimTheta = theta
        if (trimDirty && now - trimSavedAt > 5000) { trimSavedAt = now; trimDirty = false; onSetting("trim", trim) }

        // pushing forward for 1.5 s but the distance ahead and the heading haven't changed -> stuck on something
        if (curL > 0 && curR > 0) {
            if (fwdSince == 0L) { fwdSince = now; fwdTheta = theta }
            val old = aheadLog.firstOrNull { now - it.first in 1200..1800 }
            val newest = aheadLog.lastOrNull()
            if (now - fwdSince > 1500 && old != null && newest != null && now - newest.first < 400 &&
                old.second in 2..150 && abs(newest.second - old.second) <= 2 && abs(Math.toDegrees(wrap(theta - fwdTheta))) < 4
            ) {
                fwdSince = 0L
                aheadLog.clear()
                if (mode == "off") { drive("W0,0"); setCurrent(0, 0); lastCmd = ""; onEvent("stuck", "wheels pushing but not moving - stopped") }
                else bump = "obstacle"
            }
        } else fwdSince = 0L
    }

    /** Dashboard hold-to-drive: straight commands keep the heading with the gyro, all get the wheel trim. */
    fun manualDrive(l: Int, r: Int) {
        integrate()
        if (l == r && abs(l) >= 30 && usingGyro) {
            if (!holding) { holding = true; holdHeading = theta }
            val err = Math.toDegrees(wrap(theta - holdHeading))      // + = drifted left
            val turn = (err * 2).toInt().coerceIn(-20, 20)
            wheels(l + turn, r - turn, straight = true)
        } else {
            holding = false
            wheels(l, r)
        }
    }

    private suspend fun odometryLoop() {
        while (scope.isActive) {
            integrate()
            val now = SystemClock.elapsedRealtime()
            learnTrimAndStall(now)
            if (curL != 0 || curR != 0) markVisited()
            if (mode == "roam" || mode == "home") updateSweep()
            if (now - lastMapSent > 1000 && (mode != "off" || hits.length() > 0 || eyes?.tracking == true)) {
                lastMapSent = now
                val e = eyes
                if (e != null && arAligned) synchronized(hits) {
                    for ((ax, ay) in e.takeNewCells()) {
                        if (hits.length() >= 600) break
                        val (mx, my) = arToMap(ax, ay)
                        hits.put(JSONArray().put(mx.toInt()).put(my.toInt()))
                    }
                }
                val o = JSONObject().put("x", x.toInt()).put("y", y.toInt())
                    .put("theta", Math.toDegrees(theta).toInt()).put("mode", mode).put("gyro", usingGyro).put("ar", arAligned)
                synchronized(hits) {
                    o.put("hits", JSONArray(hits.toString()))
                    while (hits.length() > 0) hits.remove(0)
                }
                onMap(o)
            }
            delay(100)
        }
    }

    // ------------------------------------------------------------------ eyes

    private fun ensureDetector(): Boolean {
        if (detector != null) return true
        return try {
            val opts = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setMaxResults(4)
                .setScoreThreshold(0.28f)          // low camera often sees only legs: accept weaker detections
                .setCategoryAllowlist(listOf("person"))
                .build()
            detector = ObjectDetector.createFromOptions(ctx, opts)
            true
        } catch (e: Throwable) {
            detectorError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    private fun detect(full: Bitmap, thetaAtFrame: Double) {
        val det = detector ?: return
        val scale = 320f / max(full.width, full.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        val res = try { det.detect(BitmapImageBuilder(bmp).build()) } catch (_: Throwable) { return }
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val prev = target
        val people = res.detections()
        peopleSeen = people.size
        val best = people.maxByOrNull { d ->
            val b = d.boundingBox()
            val area = (b.width() / w) * (b.height() / h)
            val cx = b.centerX() / w
            val stick = if (prev != null && SystemClock.elapsedRealtime() - prev.at < 1500) 1f - min(1f, abs(cx - prev.cx) * 2) else 0.5f
            area * (0.6f + 0.4f * stick) * d.categories()[0].score()
        } ?: return
        val b = best.boundingBox()
        var cx = b.centerX() / w
        if (flip) cx = 1f - cx
        // person to the right of centre = clockwise = negative bearing offset
        val bearing = thetaAtFrame - (cx - 0.5f) * HFOV
        target = Target(cx, b.height() / h, SystemClock.elapsedRealtime(), bearing)
    }

    // ------------------------------------------------------------------ follow

    private fun wrap(a: Double): Double { var x = a; while (x > Math.PI) x -= 2 * Math.PI; while (x < -Math.PI) x += 2 * Math.PI; return x }

    /** Camera bumper steering: steer toward the side with more open floor (+ = right). */
    private fun visionSteer(gain: Float): Int =
        if (vision.fresh) ((vision.freeR - vision.freeL) * gain).toInt() else 0

    private suspend fun followLoop() {
        var lostTold = false
        var nearTold = false
        var searchDir = 1                      // +1 = search by spinning left (CCW)
        var phaseUntil = 0L
        var turning = false
        var searchStart = 0L
        onFace("excited")
        while (scope.isActive && mode == "follow") {
            val now = SystemClock.elapsedRealtime()
            integrate()
            val t = target
            val age = if (t == null) Long.MAX_VALUE else now - t.at
            val rel = if (t == null) 0.0 else Math.toDegrees(wrap(t.bearing - theta))   // + = person is to my left
            val dist = if (aheadFresh(now)) ahead else -1

            val b = bump
            if (b != null) {
                bump = null
                when {
                    b == "edge" -> {
                        onEvent("edge", "stopped at an edge while following")
                        wheels(-45, -45); delay(400); wheels(0, 0); delay(500)
                    }
                    b.startsWith("side") -> { turnInPlace(if (b == "side L") 1 else -1, 55); delay(200) }
                    age < 2500 && abs(rel) < 35 -> wheels(0, 0)              // that's the person's legs: wait
                    else -> {                                                // something else in the way: step around it
                        wheels(-55, -55); delay(250)
                        turnInPlace(if (vision.freeL > vision.freeR) -1 else 1, 60); delay(280)
                        wheels(0, 0)
                    }
                }
                delay(60)
                continue
            }

            when {
                // ---- I can see them (or did a moment ago): drive straight at them until ~28 cm from the legs
                t != null && age < 900 -> {
                    if (lostTold) { onEvent("found", "person in view again"); onFace("happy"); lostTold = false }
                    searchStart = 0L
                    searchDir = if (rel >= 0) 1 else -1
                    val arrived = (abs(rel) < 25 && dist in 2..FOLLOW_STOP_CM) || nogoAhead(now)   // wait at keep-out doors
                    when {
                        arrived -> {
                            if (!nearTold) { onEvent("near", "right at their feet - waiting"); onFace("love"); nearTold = true }
                            wheels(0, 0)
                        }
                        abs(rel) > 35 -> turnInPlace(if (rel > 0) -1 else 1, if (abs(rel) > 70) 75 else 60)
                        else -> {
                            if (dist > FOLLOW_STOP_CM + 15 || dist < 0) nearTold = false
                            // speed from the ultrasonic distance (or, with no echo, from how big they look)
                            var fwd = when {
                                dist in 2..45 -> 45
                                dist in 46..80 -> 65
                                dist in 81..140 -> 85
                                dist > 140 -> 100
                                t.h > 0.9f -> 50                             // no echo but they fill the view: creep
                                t.h > 0.6f -> 75
                                else -> 100                                  // far away: full speed
                            }
                            if (vision.fresh && vision.freeC < 0.25f && dist !in 2..60) fwd = min(fwd, 60)
                            val turn = (-rel * 1.8).toInt() + sideAvoid() + visionSteer(15f)
                            wheels(fwd + turn, fwd - turn)
                        }
                    }
                }
                // ---- just went out of sight: keep going the way they went (people walk faster than me)
                t != null && age < 3500 -> {
                    when {
                        nogoAhead(now) -> wheels(0, 0)                      // they went into the bathroom/balcony: wait
                        abs(rel) > 30 -> turnInPlace(if (rel > 0) -1 else 1, 70)
                        dist in 2..40 -> wheels(0, 0)
                        else -> {
                            val turn = (-rel * 1.8).toInt() + sideAvoid() + visionSteer(20f)
                            wheels(85 + turn, 85 - turn)
                        }
                    }
                }
                // ---- lost: tell Claude once, then search toward where they went - turn, hold still, look
                else -> {
                    if (!lostTold) { onEvent("lost", "can't see anyone - searching"); onFace("curious"); lostTold = true; nearTold = false }
                    if (searchStart == 0L) searchStart = now
                    if (now >= phaseUntil) {
                        turning = !turning
                        phaseUntil = now + if (turning) 380 else 600
                    }
                    if (turning) turnInPlace(-searchDir, 60) else wheels(0, 0)
                }
            }
            delay(80)
        }
    }

    // ---- head sweep only when it's useful: something within ~1 m, or the camera sees a cramped space.
    // In open space the head looks straight ahead (calmer, and the forward reading is fresher).
    private var sweeping = true
    private var sweepChangedAt = 0L
    private fun updateSweep() {
        val now = SystemClock.elapsedRealtime()
        if (now - sweepChangedAt < 1500) return
        val near = (ahead in 2..100) || (leftCm in 2..70) || (rightCm in 2..70) ||
            (vision.fresh && minOf(vision.freeL, vision.freeC, vision.freeR) < 0.45f)
        val clear = (ahead !in 2..160) && (leftCm !in 2..100) && (rightCm !in 2..100) &&
            (!vision.fresh || minOf(vision.freeL, vision.freeC, vision.freeR) > 0.6f)
        if (!sweeping && near) { sweeping = true; sweepChangedAt = now; drive("Q1") }
        else if (sweeping && clear) { sweeping = false; sweepChangedAt = now; drive("Q0") }
    }

    /** Steering correction from the side readings: push away from whichever side is close (+ = right). */
    /** IR sensors turned forward-out at the front corners (dashboard "corner bumpers"). */
    @Volatile var bumperMode = false
    @Volatile private var cornerL = false
    @Volatile private var cornerR = false
    @Volatile private var cornerTicks = 0       // telemetry replies in a row with a corner lit (filters one-off flickers)

    private fun sideAvoid(): Int {
        // the robot is wide (wires stick out): start moving away from a side at 60 cm
        var t = 0
        if (cornerL) t += 45                    // corner bumper sees something: swing that corner away hard
        if (cornerR) t -= 45
        if (eyesFresh()) {                       // depth memory: walls beside the body, even out of view
            val e = eyes!!
            if (e.leftGapCm in 0..25) t += (25 - e.leftGapCm) * 2
            if (e.rightGapCm in 0..25) t -= (25 - e.rightGapCm) * 2
        }
        if (leftCm in 2..60) t += (60 - leftCm) * 2 / 3
        if (rightCm in 2..60) t -= (60 - rightCm) * 2 / 3
        return t.coerceIn(-45, 45)
    }

    // ------------------------------------------------------------------ roam

    private var visHits = 0

    private suspend fun roamLoop() {
        var nextPause = SystemClock.elapsedRealtime() + Random.nextLong(25_000, 45_000)
        var lastPersonTold = 0L
        val blocks = ArrayDeque<Long>()
        onFace("curious")
        while (scope.isActive && mode == "roam") {
            val now = SystemClock.elapsedRealtime()
            val b = bump
            bump = null

            if (b != null && b.startsWith("side")) {          // brushed a side: steer away, keep going
                turnInPlace(if (b == "side L") 1 else -1, 55); delay(300)
                continue
            }
            // corner bumper lit for 2+ replies in a row: a soft curve is too late (the sensor only sees a few cm),
            // so back off a little and pivot away before carrying on - no scraping along walls / furniture
            if (bumperMode && cornerTicks >= 2 && (cornerL xor cornerR)) {
                val away = if (cornerL) 1 else -1                 // +1 = turn right (left corner is touching)
                wheels(-45, -45); delay(250)
                turnInPlace(away, 55); delay(350)
                wheels(0, 0); delay(60)
                cornerTicks = 0
                continue
            }
            // camera bumper: the middle of the view is blocked while a side is clearly open (wall corner, chair leg...)
            val visBlocked = vision.fresh && vision.freeC < 0.2f && maxOf(vision.freeL, vision.freeR) > 0.45f
            if (visBlocked) visHits++ else visHits = 0
            val blocked = b != null || (bumperMode && cornerTicks >= 2 && cornerL && cornerR) || (aheadFresh(now) && ahead in 2..stopCm(speed)) || (eyesFresh() && depthAhead(now) in 0..(stopCm(speed) - 8)) || visHits >= 2 || nogoAhead(now)
            if (blocked) {
                blocks.addLast(now)
                while (blocks.isNotEmpty() && now - blocks.first() > 15_000) blocks.removeFirst()
                if (b == "edge") onEvent("edge", "found an edge while roaming - turned away")
                wheels(-50, -50); delay(if (b == "edge") 600 else 300); wheels(0, 0)
                if (blocks.size >= 4) {
                    onEvent("stuck", "kept getting blocked - backing out the way I came")
                    backtrack(3000)
                    blocks.clear()
                }
                chooseWayAndTurn()
                ahead = -1
                visHits = 0
                cornerTicks = 0
                continue
            }
            if (now > nextPause) {
                wheels(0, 0)
                onEvent("pause", "stopped for a look around")
                delay(1500)
                // if the way ahead is somewhere I've already been a lot, pick a fresher direction
                if (explored(0.0) >= 3) chooseWayAndTurn()
                nextPause = SystemClock.elapsedRealtime() + Random.nextLong(20_000, 35_000)
                continue
            }
            val t = target
            if (t != null && now - t.at < 1000 && t.h > 0.5f && now - lastPersonTold > 30_000) {
                lastPersonTold = now
                onEvent("person", "someone is nearby")
            }
            hint?.let { h ->                                   // Claude asked for a direction: take it now
                if (h == "left" || h == "right" || h == "back") { hint = null; turnBy(if (h == "left") 60.0 else if (h == "right") -60.0 else 180.0) }
                else hint = null
            }
            // slow down when something is ahead or the last reading is old (the head was looking sideways / BT lag)
            var fwd = if (ahead in 2..80 || !aheadFresh(now)) minOf(speed, 70) - 20 else minOf(speed, 70)   // roam caps at 70: calmer, fewer scrapes, less power dip
            if (cornerL || cornerR) fwd = minOf(fwd, 45)                 // something at a corner: slow down while steering away
            if (eyesFresh() && depthAhead(now) in 0..90) fwd = minOf(fwd, minOf(speed, 70) - 20)   // depth sees something in my path
            if (vision.fresh && vision.freeC < 0.4f) fwd = min(fwd, speed - 20)
            val turn = sideAvoid() + visionSteer(35f)
            wheels(fwd + turn, fwd - turn)
            delay(130)
        }
    }

    // ------------------------------------------------------------------ home

    /** Remember this spot as home (robot should be standing at its home spot). */
    fun setHome() {
        integrate()
        homeX = x; homeY = y; homeSet = true
    }

    /** Printed QR codes: CLAUDEBOT-HOME at the home spot, CLAUDEBOT-NOGO at doors the robot must not pass
     *  (bathroom, balcony: the floor dips there). */
    private fun findMarkers(bmp: Bitmap, thetaAtFrame: Double) {
        val codes = try { Tasks.await(qrScanner.process(InputImage.fromBitmap(bmp, 0))) } catch (_: Throwable) { return }
        val now = SystemClock.elapsedRealtime()
        for (c in codes) {
            val v = c.rawValue ?: continue
            val box = c.boundingBox ?: continue
            var cx = box.exactCenterX() / bmp.width
            if (flip) cx = 1f - cx
            val angSize = box.width().toDouble() / bmp.width * HFOV
            val distCm = markerSizeCm / (2 * tan(angSize / 2))
            val bearing = thetaAtFrame - (cx - 0.5f) * HFOV
            if (v.startsWith("CLAUDEBOT-HOME")) {
                marker = Marker(bearing, distCm, cx, now)
                if (homeSet && distCm < 300) {               // seeing home tells us where we are: fix the map drift
                    x = homeX - distCm * cos(bearing)
                    y = homeY - distCm * sin(bearing)
                }
            } else if (v.startsWith("CLAUDEBOT-NOGO")) {
                nogo = Marker(bearing, distCm, cx, now)
            }
        }
    }

    @Volatile private var nogo: Marker? = null
    private var nogoToldAt = 0L

    /** A keep-out door is close ahead -> treat it like a wall (turn away / stop following through it). */
    private fun nogoAhead(now: Long): Boolean {
        val n = nogo ?: return false
        if (now - n.at > 1200) return false
        val rel = Math.toDegrees(wrap(n.bearing - theta))
        val close = n.distCm < 110 && abs(rel) < 45
        if (close && now - nogoToldAt > 20_000) { nogoToldAt = now; onEvent("nogo", "keep-out door ahead (bathroom/balcony) - not going in") }
        return close
    }

    private suspend fun homeLoop() {
        onFace("happy")
        var searchTurns = 0.0
        var lastTheta = theta
        var phaseUntil = 0L
        var turning = false
        val started = SystemClock.elapsedRealtime()
        while (scope.isActive && mode == "home") {
            val now = SystemClock.elapsedRealtime()
            integrate()
            val b = bump
            bump = null
            val m = marker?.takeIf { now - it.at < 900 }
            val dist = if (aheadFresh(now)) ahead else -1
            if (m != null) {
                // ---- I can see the home marker: drive to it
                searchTurns = 0.0
                val rel = Math.toDegrees(wrap(m.bearing - theta))
                if (m.distCm < 35 || (dist in 2..25 && abs(rel) < 20)) {
                    wheels(0, 0)
                    integrate()
                    if (homeSet) { x = homeX; y = homeY }
                    onFace("love")
                    finish("home", "arrived home")
                    return
                }
                if (b != null && b != "edge") { wheels(0, 0); delay(200); continue }
                if (abs(rel) > 20) turnInPlace(if (rel > 0) -1 else 1, 55)
                else {
                    val fwd = if (m.distCm < 80) 45 else 70
                    val turn = (-rel * 1.6).toInt()
                    wheels(fwd + turn, fwd - turn)
                }
            } else {
                val dx = homeX - x
                val dy = homeY - y
                val far = hypot(dx, dy)
                if (!homeSet || far < 45) {
                    // ---- should be close: spin slowly looking for the QR
                    if (now >= phaseUntil) { turning = !turning; phaseUntil = now + if (turning) 350 else 700 }
                    if (turning) turnInPlace(1, 50) else wheels(0, 0)
                    searchTurns += abs(wrap(theta - lastTheta))
                    if (searchTurns > 4 * Math.PI || now - started > 120_000) {
                        wheels(0, 0)
                        finish("error", "couldn't find my home marker")
                        return
                    }
                } else {
                    // ---- head toward where home is on the map, avoiding things on the way
                    val blocked = b != null || (dist in 2..stopCm(60)) || (vision.fresh && vision.freeC < 0.2f) || nogoAhead(now)
                    if (blocked) {
                        wheels(-50, -50); delay(300); wheels(0, 0)
                        turnBy(if (vision.freeL >= vision.freeR) 50.0 else -50.0)
                        val until = SystemClock.elapsedRealtime() + 700
                        while (SystemClock.elapsedRealtime() < until && mode == "home" && bump == null) { wheels(60, 60); delay(100) }
                        continue
                    }
                    val rel = Math.toDegrees(wrap(atan2(dy, dx) - theta))
                    if (abs(rel) > 25) turnInPlace(if (rel > 0) -1 else 1, 55)
                    else {
                        val fwd = if (far < 100) 50 else 70
                        val turn = (-rel * 1.5).toInt() + sideAvoid() + visionSteer(25f)
                        wheels(fwd + turn, fwd - turn)
                    }
                }
            }
            lastTheta = theta
            delay(90)
        }
    }

    // ------------------------------------------------------------------ calibration

    /** Learn how fast the robot really drives: face a wall 1-2.5 m away, drive 1 s, compare the distances. */
    private suspend fun calibrateLoop() {
        val d0 = readDist()
        if (d0 == null || d0 !in 80..250) {
            finish("error", "calibration needs a wall straight ahead, 1 to 2.5 m away (saw ${d0 ?: "nothing"} cm)"); return
        }
        val pct = 60
        val until = SystemClock.elapsedRealtime() + 1000
        while (SystemClock.elapsedRealtime() < until && mode == "calibrate") { wheels(pct, pct); delay(100) }
        wheels(0, 0)
        delay(400)
        val d1 = readDist()
        if (d1 == null || d1 >= d0) { finish("error", "calibration failed (no movement measured)"); return }
        val k = ((d0 - d1) / 1.0 / pct).toFloat()
        if (k in 0.15f..2.0f) {
            cmPerSecPerPct = k
            onSetting("cm_per_pct", k)
            finish("calibrated", "drove ${d0 - d1} cm in 1 s at $pct% -> ${"%.2f".format(k)} cm/s per %")
        } else finish("error", "calibration gave a strange result ($k) - not saved")
    }

    /** End the current mode and report how it went. */
    private fun finish(state: String, detail: String) {
        stop(silent = true)
        onEvent(state, detail)
    }

    private suspend fun readDist(): Int? {
        val vals = mutableListOf<Int>()
        repeat(3) {
            val w = CompletableDeferred<String>()
            distWaiter = w
            drive("D")
            val r = withTimeoutOrNull(1000) { w.await() }
            distWaiter = null
            r?.split(" ")?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { vals += it }
            delay(80)
        }
        return vals.sorted().getOrNull(vals.size / 2)
    }

    /** Stop, look in 5 directions, turn toward the most open one. */
    private suspend fun chooseWayAndTurn() {
        val scan = scan()
        // "SCAN 150:d 120:d 90:d 60:d 30:d"  (150 = left)
        val dirs = scan?.split(" ")?.drop(1)?.mapNotNull {
            val p = it.split(":")
            val a = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val d = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            // -1 = no echo. That can mean "wide open", but just as often a wall seen at an angle or a soft sofa
            // that swallowed the sound. Treat it as "probably open-ish": it loses to a real long reading.
            var dd = if (d < 0) UNKNOWN_CM else d
            // depth memory knows this direction better than one sound ping (glossy / angled walls, chair legs)
            if (eyesFresh()) { val c = eyes!!.clearance((a - 90).toDouble()); if (c >= 0) dd = minOf(dd, c) }
            (a - 90) to dd
        } ?: emptyList()
        dirs.forEach { (a, d) -> if (d != UNKNOWN_CM) addHit(d, a.toDouble()) }
        val open = dirs.filter { it.second > 45 }
        // explore with a purpose: prefer open directions that lead somewhere I haven't been yet
        val pick = if (open.isNotEmpty()) open.maxBy { (a, d) ->
            minOf(d, 250) - 35 * explored(a.toDouble()) + Random.nextInt(0, 15)
        } else null
        when {
            pick == null -> turnBy(if (Random.nextBoolean()) 150.0 else -150.0)   // boxed in: turn around
            pick.first != 0 -> turnBy(pick.first * 1.1)
        }
    }

    private suspend fun scan(): String? {
        val w = CompletableDeferred<String>()
        scanWaiter = w
        setCurrent(0, 0)
        drive("C")
        val r = withTimeoutOrNull(3500) { w.await() }
        scanWaiter = null
        lastCmd = ""
        return r
    }

    /** Turn in place by this many degrees (positive = left / counter-clockwise).
     *  With the gyroscope it turns until the heading really changed by that much; otherwise by timing. */
    private suspend fun turnBy(deg: Double) {
        val dirFor = { d: Double -> if (d > 0) -1 else 1 }   // turnInPlace(+1) spins right
        if (usingGyro) {
            val target = theta + Math.toRadians(deg)
            val until = SystemClock.elapsedRealtime() + 4000
            while (SystemClock.elapsedRealtime() < until && mode != "off") {
                integrate()
                val left = Math.toDegrees(wrap(target - theta))
                if (abs(left) < 6) break
                turnInPlace(dirFor(left), if (abs(left) < 25) 42 else if (eyes?.tracking == true) 50 else 58)   // slow down near the target (AR loses track on fast spins)
                delay(40)
            }
        } else {
            val pct = 55
            val ms = (abs(deg) / (pct * degPerSecPerPct) * 1000).toLong().coerceIn(80, 3000)
            val until = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < until && mode != "off") { turnInPlace(dirFor(deg), pct); delay(60) }
        }
        wheels(0, 0); delay(120)
    }

    /** Replay the last few seconds of driving backwards, to get out of a dead end. */
    private suspend fun backtrack(maxMs: Long) {
        setCurrent(0, 0)
        val segs = mutableListOf<Seg>()
        var total = 0L
        for (s in history.reversed()) {
            if (total >= maxMs) break
            segs += s; total += s.ms
        }
        history.clear()
        for (s in segs) {
            if (mode != "roam") return
            val until = SystemClock.elapsedRealtime() + min(s.ms, 1500)
            while (SystemClock.elapsedRealtime() < until && bump == null) { wheels(-s.l, -s.r); delay(100) }
            if (bump != null) { bump = null; break }        // backed into something: stop replaying
        }
        wheels(0, 0)
    }

    // ------------------------------------------------------------------ wheels

    private fun turnInPlace(dir: Int, pct: Int) = wheels(dir * pct, -dir * pct)

    /** The last distance reading is recent enough to trust. */
    private fun aheadFresh(now: Long) = now - aheadAt < 500

    /** Stop distance grows with speed: the reading is ~0.3-0.5 s old by the time we act on it. */
    private fun stopCm(pct: Int) = 25 + pct / 3                  // 65% -> 46 cm, 45% -> 40 cm

    private var lastCmd = ""
    private var lastCmdAt = 0L

    /** Send wheel speeds; tiny values are bumped up so the motors actually turn.
     *  Unchanged commands are only repeated every 300 ms (keep-alive), to keep the serial line quiet. */
    private fun wheels(l: Int, r: Int, straight: Boolean = false) {
        fun fix(v: Int): Int {
            // power cap: above ~80% the motors pull the battery down so hard that the Bluetooth module resets
            val c = (v.coerceIn(-maxPower, maxPower) / 3) * 3
            return if (c != 0 && abs(c) < 35) 35 * (if (c > 0) 1 else -1) else c
        }
        // remember when we mean to go straight (to learn the trim)
        val dir = if ((l == r || straight) && abs(l) >= 40) (if (l > 0) 1 else -1) else 0
        if (dir != straightDir) { straightDir = dir; straightSince = SystemClock.elapsedRealtime(); trimTheta = theta }
        // apply the trim when both wheels go the same way (not on spins)
        var lt = l; var rt = r
        if (l != 0 && r != 0 && (l > 0) == (r > 0)) {
            lt = (l * (1 - trim)).toInt(); rt = (r * (1 + trim)).toInt()
        }
        val fl = fix(lt)
        val fr = fix(rt)
        val body = "W$fl,$fr"
        val cmd = "$body*${checksum(body)}"                      // firmware v2.7 drops garbled commands
        val now = SystemClock.elapsedRealtime()
        if (cmd == lastCmd && now - lastCmdAt < 300) return
        if (fl != curL || fr != curR) setCurrent(fl, fr)
        lastCmd = cmd
        lastCmdAt = now
        drive(cmd)
    }

    private fun checksum(s: String): Int { var x = 0; for (c in s) x = x xor c.code; return x and 0xFF }

    fun status(): String = "$mode${if (mode != "off") " people=$peopleSeen ahead=$ahead L=$leftCm R=$rightCm" +
        (if (vision.fresh) " floor=%.1f/%.1f/%.1f".format(vision.freeL, vision.freeC, vision.freeR) else "") +
        (if (eyesFresh()) " depth=${eyes!!.aheadCm}/${eyes!!.leftGapCm}/${eyes!!.rightGapCm}" else "") else ""}"

    fun shutdown() {
        stop(silent = true)
        odoJob?.cancel()
        try { detector?.close() } catch (_: Throwable) {}
    }
}
