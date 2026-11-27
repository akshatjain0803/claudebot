package com.akshat.claudebot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread
import kotlin.math.max

/** Takes a small JPEG snapshot from the front camera (same side as the face) on request. */
class CameraSnap(private val activity: ComponentActivity) {
    private var capture: ImageCapture? = null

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
                provider.unbindAll()
                provider.bindToLifecycle(activity, selector, ic)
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

    private fun encode(jpeg: ByteArray, rotation: Int, maxSide: Int): String {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        val scale = maxSide.toFloat() / max(src.width, src.height)
        val m = Matrix()
        if (scale < 1f) m.postScale(scale, scale)
        if (rotation != 0) m.postRotate(rotation.toFloat())
        val out: Bitmap = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
