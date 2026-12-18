package com.marvis.ai.core.automation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** Result of one camera capture: a compressed JPEG for the Brain AI and the text found on-device by ML Kit (offline OCR). */
class Shot(val jpeg: ByteArray?, val text: String)

object VisionBridge {
    @Volatile private var pending: CompletableDeferred<Shot?>? = null

    /** Opens the camera screen (asks for the camera permission right there, only now), takes one photo, closes. Null if denied. */
    suspend fun capture(ctx: Context, timeoutMs: Long = 45_000): Shot? {
        val d = CompletableDeferred<Shot?>()
        pending = d
        if (!Launcher.start(ctx, Intent(ctx, VisionActivity::class.java))) { pending = null; return null }
        val r = withTimeoutOrNull(timeoutMs) { d.await() }
        pending = null
        return r
    }

    internal fun deliver(s: Shot?) { pending?.complete(s) }
}

/**
 * A plain View screen (no Compose): live preview, a 2-second "hold steady", one shot, on-device OCR, done.
 * Camera permission is requested here and nowhere else; if the user says no the command just ends.
 */
class VisionActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var delivered = false
    private lateinit var hint: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#05070A")) }
        val preview = PreviewView(this)
        root.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hint = TextView(this).apply {
            setTextColor(Color.parseColor("#F2F2F2")); textSize = 18f; gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#B005070A")); setPadding(32, 32, 32, 32); text = "Allow the camera to continue"
        }
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)

        val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera(preview) else finishWith(null)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera(preview)
        else ask.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera(pv: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val previewUse = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUse, capture)
                hint.text = "Hold steady…"
                main.postDelayed({ shoot(capture) }, 2000)
            } catch (e: Exception) { finishWith(null) }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun shoot(capture: ImageCapture) {
        if (delivered) return
        capture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bmp: Bitmap? = try {
                    val raw = image.toBitmap()
                    val rot = image.imageInfo.rotationDegrees
                    val m = Matrix().apply { postRotate(rot.toFloat()) }
                    val scale = 1280f / maxOf(raw.width, raw.height).coerceAtLeast(1)
                    if (scale < 1f) m.postScale(scale, scale)
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                } catch (e: Exception) { null } finally { image.close() }
                if (bmp == null) { main.post { finishWith(null) }; return }
                val jpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
                // Offline OCR with ML Kit: books, notes, error messages. Nothing leaves the phone for this step.
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { r -> main.post { finishWith(Shot(jpeg, r.text.trim())) } }
                    .addOnFailureListener { main.post { finishWith(Shot(jpeg, "")) } }
            }
            override fun onError(exception: ImageCaptureException) { main.post { finishWith(null) } }
        })
    }

    private fun finishWith(s: Shot?) {
        if (delivered) return
        delivered = true
        VisionBridge.deliver(s)
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        executor.shutdown()
        if (!delivered) { delivered = true; VisionBridge.deliver(null) }
        super.onDestroy()
    }
}
