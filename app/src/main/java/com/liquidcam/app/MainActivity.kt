package com.liquidcam.app

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Chronometer
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var timer: Chronometer
    private lateinit var focusRing: View
    private lateinit var shutterInner: View
    private lateinit var btnFlash: ImageView
    private lateinit var chips: List<TextView>
    private lateinit var modes: List<TextView>

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var lens = CameraSelector.LENS_FACING_BACK
    private var mode = 0 // 0 foto, 1 video, 2 live
    private var flashOn = false
    private var busy = false
    private val handler = Handler(Looper.getMainLooper())
    private val executor by lazy { ContextCompat.getMainExecutor(this) }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasCamera()) startCamera() else {
            Toast.makeText(this, "Izin kamera diperlukan", Toast.LENGTH_LONG).show(); finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        timer = findViewById(R.id.timer)
        focusRing = findViewById(R.id.focusRing)
        shutterInner = findViewById(R.id.shutterInner)
        btnFlash = findViewById(R.id.btnFlash)
        chips = listOf(R.id.z05, R.id.z1, R.id.z2).map { findViewById<TextView>(it) }
        modes = listOf(R.id.mPhoto, R.id.mVideo, R.id.mLive).map { findViewById<TextView>(it) }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            findViewById<View>(R.id.topWrap).setPadding(0, b.top, 0, 0)
            val bw = findViewById<View>(R.id.bottomWrap)
            bw.setPadding(0, 0, 0, b.bottom + (24 * resources.displayMetrics.density).toInt())
            insets
        }

        val ratios = listOf(0.5f, 1f, 2f)
        chips.forEachIndexed { i, c -> c.setOnClickListener { setZoom(ratios[i]) } }
        modes.forEachIndexed { i, m -> m.setOnClickListener { setMode(i) } }
        findViewById<View>(R.id.shutter).setOnClickListener { onShutter(it) }
        findViewById<View>(R.id.btnFlip).setOnClickListener {
            lens = if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            bind()
        }
        btnFlash.setOnClickListener {
            flashOn = !flashOn
            btnFlash.setColorFilter(if (flashOn) 0xFFFFD60A.toInt() else Color.WHITE)
            imageCapture?.flashMode = if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
            camera?.cameraControl?.enableTorch(flashOn && mode == 1)
        }

        val sd = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return true
                setZoom(z.zoomRatio * d.scaleFactor); return true
            }
        })
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { focus(e.x, e.y); return true }
        })
        preview.setOnTouchListener { v, e -> sd.onTouchEvent(e); gd.onTouchEvent(e); if (e.action == MotionEvent.ACTION_UP) v.performClick(); true }

        updateModeUi()
        val need = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (hasCamera()) startCamera() else permLauncher.launch(need.toTypedArray())
    }

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); preview.post { bind() } }, executor)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind() {
        val p = provider ?: return
        if (recording != null) stopRecording()
        p.unbindAll()
        val selector = CameraSelector.Builder().requireLensFacing(lens).build()
        val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val ic = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF).build()
        val recorder = Recorder.Builder().setQualitySelector(
            QualitySelector.fromOrderedList(
                listOf(Quality.UHD, Quality.FHD, Quality.HD),
                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))).build()
        val vb = VideoCapture.Builder(recorder)
        // Stabilizer: EIS (digital) + OIS (optik) lewat Camera2 interop
        Camera2Interop.Extender(vb)
            .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            .setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val vc = vb.build()

        fun group(vararg u: UseCase): UseCaseGroup {
            val g = UseCaseGroup.Builder().addUseCase(pv)
            u.forEach { g.addUseCase(it) }
            preview.viewPort?.let { g.setViewPort(it) }
            return g.build()
        }
        try {
            camera = when (mode) {
                0 -> p.bindToLifecycle(this, selector, group(ic))
                1 -> p.bindToLifecycle(this, selector, group(vc))
                else -> try { p.bindToLifecycle(this, selector, group(ic, vc)) }
                catch (e: Exception) {
                    p.unbindAll()
                    toast("HP ini belum support Live penuh, jadi foto biasa")
                    p.bindToLifecycle(this, selector, group(ic))
                }
            }
        } catch (e: Exception) {
            toast("Gagal membuka kamera: ${e.message}"); return
        }
        imageCapture = ic
        videoCapture = vc
        camera?.cameraControl?.enableTorch(flashOn && mode == 1)
        camera?.cameraInfo?.zoomState?.observe(this) { z ->
            chips[0].visibility = if (z.minZoomRatio <= 0.55f) View.VISIBLE else View.GONE
            val r = z.zoomRatio
            val vals = listOf(0.5f, 1f, 2f)
            val sel = chips.indices.filter { chips[it].visibility == View.VISIBLE }.minByOrNull { abs(vals[it] - r) }
            chips.forEachIndexed { i, c ->
                c.setTextColor(if (i == sel) 0xFFFFD60A.toInt() else Color.WHITE)
                c.setBackgroundResource(if (i == sel) R.drawable.chip_sel else 0)
            }
        }
    }

    private fun setZoom(r: Float) {
        val cam = camera ?: return
        val z = cam.cameraInfo.zoomState.value ?: return
        cam.cameraControl.setZoomRatio(r.coerceIn(z.minZoomRatio, z.maxZoomRatio))
    }

    private fun focus(x: Float, y: Float) {
        val cam = camera ?: return
        val point = preview.meteringPointFactory.createPoint(x, y)
        cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
        focusRing.x = x - focusRing.width / 2f
        focusRing.y = y - focusRing.height / 2f
        focusRing.visibility = View.VISIBLE
        focusRing.alpha = 1f; focusRing.scaleX = 1.4f; focusRing.scaleY = 1.4f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(200).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(700).setDuration(300).withEndAction { focusRing.visibility = View.GONE }.start()
        }.start()
    }

    private fun setMode(m: Int) {
        if (busy || m == mode) return
        mode = m
        updateModeUi()
        bind()
    }

    private fun updateModeUi() {
        modes.forEachIndexed { i, t ->
            t.setBackgroundResource(if (i == mode) R.drawable.mode_sel else 0)
            t.setTextColor(if (i == mode) 0xFFFFD60A.toInt() else Color.WHITE)
        }
        shutterInner.setBackgroundResource(if (mode == 1) R.drawable.inner_red else R.drawable.inner_white)
    }

    private fun onShutter(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        when (mode) {
            0 -> takePhoto()
            1 -> if (recording == null) startRecording("VID") else stopRecording()
            else -> if (!busy) {
                busy = true
                val withVideo = videoCapture != null && camera != null && try { startRecording("LIVE"); true } catch (e: Exception) { false }
                if (withVideo) {
                    handler.postDelayed({ takePhoto() }, 1200)
                    handler.postDelayed({ stopRecording(); busy = false }, 3000)
                } else { takePhoto(); busy = false }
            }
        }
    }

    private fun ts() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_${ts()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/LiquidCam")
        }
        val meta = ImageCapture.Metadata().apply { isReversedHorizontal = lens == CameraSelector.LENS_FACING_FRONT }
        val o = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            .setMetadata(meta).build()
        preview.animate().alpha(0.4f).setDuration(60).withEndAction { preview.animate().alpha(1f).setDuration(120).start() }.start()
        ic.takePicture(o, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { if (mode != 2) toast("Foto tersimpan ✓") else toast("Live Photo tersimpan ✓") }
            override fun onError(e: ImageCaptureException) { toast("Gagal: ${e.message}") }
        })
    }

    private fun startRecording(prefix: String) {
        val vc = videoCapture ?: return
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_${ts()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/LiquidCam")
        }
        val o = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(cv).build()
        var pr = vc.output.prepareRecording(this, o)
        if (hasMic()) pr = pr.withAudioEnabled()
        recording = pr.start(executor) { ev ->
            if (ev is VideoRecordEvent.Finalize) {
                recording = null
                if (ev.hasError() && ev.error != VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) toast("Video gagal: ${ev.error}")
                else if (prefix == "VID" && !ev.hasError()) toast("Video tersimpan ✓")
            }
        }
        if (prefix == "VID") {
            timer.base = SystemClock.elapsedRealtime(); timer.visibility = View.VISIBLE; timer.start()
            shutterInner.setBackgroundResource(R.drawable.inner_rec)
            shutterInner.animate().scaleX(0.55f).scaleY(0.55f).setDuration(150).start()
            camera?.cameraControl?.enableTorch(flashOn)
        }
    }

    private fun stopRecording() {
        recording?.stop()
        timer.stop(); timer.visibility = View.INVISIBLE
        shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
        updateModeUi()
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
}
