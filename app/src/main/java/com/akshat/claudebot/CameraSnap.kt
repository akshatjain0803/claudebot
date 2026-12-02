package com.akshat.claudebot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import androidx.activity.ComponentActivity
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.max

/** Takes a small JPEG snapshot from the front camera (same side as the face) on request. */
class CameraSnap(private val activity: ComponentActivity) {
    private var capture: ImageCapture? = null
    private var analysis: ImageAnalysis? = null
    private val liveExec = Executors.newSingleThreadExecutor()

    /** A frame consumer: gets upright bitmaps at most fps times per second. */
    private class Consumer(val gapMs: Long, val fn: (Bitmap) -> Unit) { var last = 0L }
    private val consumers = java.util.concurrent.ConcurrentHashMap<String, Consumer>()

    /** Live view: calls onFrame(base64 jpeg) ~fps times per second until stopLive(). */
    val live: Boolean get() = consumers.containsKey("live")

    fun startLive(fps: Int = 4, maxSide: Int = 480, onFrame: (String) -> Unit) =
        addConsumer("live", fps) { bmp ->
            val shown = liveOverlay?.let { f -> try { f(bmp) } catch (_: Throwable) { bmp } } ?: bmp
            onFrame(encodeBitmap(shown, 0, maxSide, 55))
        }

    /** Drawn over live-view frames only (AR eyes: depth map + distances). */
    @Volatile var liveOverlay: ((Bitmap) -> Bitmap)? = null

    // ---- frames from somewhere else (ARCore owns the rear camera; CameraX is not used then)
    @Volatile var external: (() -> Bitmap?)? = null
    private val feedExec = Executors.newSingleThreadExecutor()
    @Volatile private var feeding = false

    /** Does any consumer want a frame now? (the AR thread only converts a picture when someone needs it) */
    fun wantsFrame(): Boolean {
        if (feeding) return false
        val now = SystemClock.elapsedRealtime()
        return consumers.values.any { now - it.last >= it.gapMs }
    }

    /** Hand a frame to the consumers that are due - on our own thread, so the AR loop never waits for a detector. */
    fun feed(bmp: Bitmap) {
        if (feeding) return
        val now = SystemClock.elapsedRealtime()
        val due = consumers.values.filter { now - it.last >= it.gapMs }
        if (due.isEmpty()) return
        due.forEach { it.last = now }
        feeding = true
        feedExec.execute {
            try { for (c in due) try { c.fn(bmp) } catch (_: Exception) {} } finally { feeding = false }
        }
    }

    /** Let go of the camera (AR eyes are taking it). */
    fun unbind() {
        try { ProcessCameraProvider.getInstance(activity).get().unbindAll() } catch (_: Exception) {}
        capture = null; analysis = null
    }

    fun stopLive() = removeConsumer("live")

    fun addConsumer(name: String, fps: Int, fn: (Bitmap) -> Unit) {
        consumers[name] = Consumer(1000L / fps.coerceIn(1, 15), fn)
        ensureAnalyzer()
    }

    fun removeConsumer(name: String) {
        consumers.remove(name)
        if (consumers.isEmpty()) analysis?.clearAnalyzer()
    }

    private fun ensureAnalyzer() {
        if (external != null) return
        val a = analysis ?: return
        a.setAnalyzer(liveExec) { img ->
            try {
                val now = SystemClock.elapsedRealtime()
                val due = consumers.values.filter { now - it.last >= it.gapMs }
                if (due.isNotEmpty()) {
                    var bmp = img.toBitmap()
                    val rot = img.imageInfo.rotationDegrees
                    if (rot != 0) {
                        val m = Matrix().apply { postRotate(rot.toFloat()) }
                        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    }
                    for (c in due) {
                        c.last = now
                        try { c.fn(bmp) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }
    }

    fun bind() {
        external = null
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val provider = future.get()
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                    CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val an = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                provider.unbindAll()
                try {
                    provider.bindToLifecycle(activity, selector, ic, an)
                    analysis = an
                    if (consumers.isNotEmpty()) ensureAnalyzer()
                } catch (e: Exception) {
                    provider.unbindAll()
                    provider.bindToLifecycle(activity, selector, ic)   // phone can't do both at once
                }
                capture = ic
            } catch (e: Exception) {
                capture = null
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    /** Calls back with (base64 jpeg, error). */
    fun take(maxSide: Int = 640, callback: (String?, String?) -> Unit) {
        external?.let { src ->
            val b = src() ?: return callback(null, "camera warming up")
            thread { try { callback(encodeBitmap(b, 0, maxSide, 70), null) } catch (e: Exception) { callback(null, e.message ?: "encode failed") } }
            return
        }
        val ic = capture ?: return callback(null, "camera not ready")
        ic.takePicture(ContextCompat.getMainExecutor(activity), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bytes: ByteArray
                val rotation: Int
                try {
                    val buf = image.planes[0].buffer
                    bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    rotation = image.imageInfo.rotationDegrees
                } catch (e: Exception) {
                    image.close()
                    callback(null, e.message ?: "capture failed")
                    return
                }
                image.close()
                thread {
                    try {
                        callback(encode(bytes, rotation, maxSide), null)
                    } catch (e: Exception) {
                        callback(null, e.message ?: "encode failed")
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                callback(null, exception.message ?: "capture error")
            }
        })
    }

    private fun encode(jpeg: ByteArray, rotation: Int, maxSide: Int): String =
        encodeBitmap(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size), rotation, maxSide, 70)

    private fun encodeBitmap(src: Bitmap, rotation: Int, maxSide: Int, quality: Int): String {
        val scale = maxSide.toFloat() / max(src.width, src.height)
        val m = Matrix()
        if (scale < 1f) m.postScale(scale, scale)
        if (rotation != 0) m.postRotate(rotation.toFloat())
        val out: Bitmap = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
