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
    @Volatile private var lastFrameAt = 0L

    /** Live view: calls onFrame(base64 jpeg) ~fps times per second until stopLive(). */
    @Volatile var live = false
        private set

    fun startLive(fps: Int = 4, maxSide: Int = 480, onFrame: (String) -> Unit) {
        val a = analysis ?: return
        live = true
        val gap = 1000L / fps.coerceIn(1, 10)
        a.setAnalyzer(liveExec) { img ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (live && now - lastFrameAt >= gap) {
                    lastFrameAt = now
                    val bmp = img.toBitmap()
                    onFrame(encodeBitmap(bmp, img.imageInfo.rotationDegrees, maxSide, 55))
                }
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }
    }

    fun stopLive() {
        live = false
        analysis?.clearAnalyzer()
    }

    fun bind() {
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
