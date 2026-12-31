package com.pocopano.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.pocopano.camera.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), Camera2Controller.Listener {

    private companion object {
        const val TAG = "MainActivity"
        const val MIN_CAPTURE_INTERVAL_MS = 650L
        const val PREFS = "pano001_settings"
        const val DEFAULT_MAX_FRAMES = 20
        const val DEFAULT_OVERLAP_PERCENT = 45
        const val DEFAULT_MAX_TILT_DEG = 10
    }

    private enum class State { IDLE, RECORDING, STITCHING }

    private lateinit var binding: ActivityMainBinding
    private lateinit var camera: Camera2Controller
    private lateinit var sensorTracker: SensorTracker
    private val engine = PanoramaEngine()

    // Aşağıdaki durumun tamamına yalnızca ana iş parçacığından erişilir.
    private var state = State.IDLE
    private val capturedFrames = ArrayList<CapturedFrame>()
    /** Her yeni çekimde artar; önceki çekimden geç gelen kareler böylece ayıklanır. */
    private var panoramaToken = 0
    private var pendingCaptures = 0
    private var lastCaptureMs = 0L
    private var lastGuide = ""
    private var waitingForCameraLock = false
    private var settings = AppSettings()
    private var frameSize: Size? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 90
    private var focalNormalized = CylinderGeometry.DEFAULT_FOCAL_NORMALIZED
    private var stepAngleDeg = 27f

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openCameraIfReady() else toast("Kamera izni gerekli.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = loadSettings()

        // targetSdk 35 ile Android 15 uygulamayı sistem çubuklarının altına çizer.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val cores = Runtime.getRuntime().availableProcessors()
        binding.tvHardwareStats.text = "RAM Havuzu: $maxHeapMb MB • CPU: $cores Çekirdek • GPU: GLES 3"

        sensorTracker = SensorTracker(this, ::onPose)
        camera = Camera2Controller(this, { sensorTracker.currentYawDeg }, this)

        binding.previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) = openCameraIfReady()
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) =
                configurePreviewTransform(w, h)
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                camera.close()
                return true
            }
        }

        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnCapture.setOnClickListener {
            when (state) {
                State.IDLE -> startPanorama()
                State.RECORDING -> captureFrame()
                State.STITCHING -> Unit
            }
        }
        binding.btnCancel.setOnClickListener { resetPanorama() }
        binding.btnFinish.setOnClickListener { finishAndStitch() }

        updateUi()
        applySettings()
        if (!hasCameraPermission()) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        sensorTracker.start()
        openCameraIfReady()
    }

    override fun onPause() {
        super.onPause()
        sensorTracker.stop()
        camera.close()
        // Çekilen kareler saklanır; kullanıcı dönünce birleştirebilir ya da baştan başlayabilir.
        if (state == State.RECORDING) stopRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        camera.release()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** İzin, ekran ve önizleme yüzeyi hangi sırayla hazır olursa olsun güvenle çağrılabilir. */
    private fun openCameraIfReady() {
        val texture = binding.previewView.surfaceTexture ?: return
        if (hasCameraPermission() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            camera.open(texture)
        }
    }

    // --- Camera2Controller.Listener (kamera iş parçacığından gelir) ---

    override fun onCameraReady(
        size: Size,
        previewSize: Size,
        sensorOrientation: Int,
        focalNormalized: Float
    ) = runOnUiThread {
        frameSize = size
        this.previewSize = previewSize
        this.sensorOrientation = sensorOrientation
        this.focalNormalized = focalNormalized
        val fovDeg = Math.toDegrees(2 * atan(0.5 / focalNormalized)).toFloat()
        stepAngleDeg = fovDeg * (1f - settings.overlapPercent / 100f)
        val mp = size.width.toLong() * size.height / 1_000_000.0
        binding.tvResolution.text =
            "Kare: ${size.height}×${size.width} (${"%.1f".format(mp)} MP) • Görüş: ${fovDeg.roundToInt()}°"
        configurePreviewTransform(binding.previewView.width, binding.previewView.height)
    }

    override fun onCameraLocked() = runOnUiThread {
        if (state != State.RECORDING || !waitingForCameraLock) return@runOnUiThread
        waitingForCameraLock = false
        binding.tvGuideStatus.text = if (sensorTracker.isAvailable) {
            "Pozlama ve odak hazır. Yavaşça yana çevirin."
        } else {
            "Dönüş sensörü yok: çevirirken EK KARE ÇEK'e dokunun."
        }
        updateUi()
        if (capturedFrames.isEmpty() && pendingCaptures == 0) captureFrame()
    }

    override fun onFrameCaptured(token: Int, jpeg: ByteArray, yawDeg: Float?) = runOnUiThread {
        if (token != panoramaToken) return@runOnUiThread
        pendingCaptures--
        capturedFrames += CapturedFrame(jpeg, yawDeg)
        yawDeg?.let { sensorTracker.coverage.markCaptured(it) }
        updateUi()
    }

    override fun onCaptureFailed(token: Int) = runOnUiThread {
        if (token != panoramaToken) return@runOnUiThread
        pendingCaptures--
        // Çekilemeyen açı kapsanmış sayılmasın; otomatik çekim orayı yeniden denesin.
        sensorTracker.coverage.resetTo(capturedFrames.mapNotNull { it.yawDeg })
        toast("Kare yakalanamadı, tekrar deneyin.")
        // İlk kare yoksa otomatik çekimin referans açısı da yoktur; başlangıca dön.
        if (state == State.RECORDING && capturedFrames.isEmpty() && pendingCaptures == 0) resetPanorama()
    }

    override fun onError(message: String) = runOnUiThread {
        toast(message)
        if (waitingForCameraLock) stopRecording()
    }

    // --- Çekim akışı ---

    private fun onPose(pose: CameraPose) {
        val outside = sensorTracker.coverage.outsideDeg()
        val tilted = abs(pose.pitchDeg) > settings.maxTiltDegrees ||
            abs(pose.rollDeg) > settings.maxTiltDegrees
        binding.panoramaGuide.update(pose, outside, stepAngleDeg, focalNormalized, tilted)
        if (state != State.RECORDING) return
        val guide = when {
            sensorTracker.coverage.sweepDeg() + stepAngleDeg > 360f -> "Tam tur tamamlandı. Birleştir'e dokunun."
            capturedFrames.size + pendingCaptures >= settings.maxFrames -> "En fazla kareye ulaşıldı. Birleştir'e dokunun."
            tilted -> "Telefonu düz tutun; otomatik çekim bekliyor."
            else -> {
                if (abs(outside) >= stepAngleDeg &&
                    SystemClock.elapsedRealtime() - lastCaptureMs > MIN_CAPTURE_INTERVAL_MS
                ) {
                    captureFrame()
                }
                "Yavaşça sağa veya sola çevirin • ${abs(outside).roundToInt()}° / ${stepAngleDeg.roundToInt()}°"
            }
        }
        // Saniyede ~50 sensör olayı gelir; metin değişmediyse ekranı yeniden ölçtürme.
        if (guide != lastGuide) {
            lastGuide = guide
            binding.tvGuideStatus.text = guide
        }
    }

    private fun startPanorama() {
        if (!hasCameraPermission()) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (frameSize == null) {
            toast("Kamera henüz hazır değil.")
            return
        }
        clearFrames()
        state = State.RECORDING
        lastGuide = ""
        waitingForCameraLock = true
        camera.setLocked(true)
        updateUi()
        binding.tvGuideStatus.text = "Pozlama ve odak sabitleniyor..."
    }

    private fun captureFrame() {
        if (waitingForCameraLock || capturedFrames.size + pendingCaptures >= settings.maxFrames) return
        lastCaptureMs = SystemClock.elapsedRealtime()
        pendingCaptures++
        sensorTracker.currentYawDeg?.let { sensorTracker.coverage.markCaptured(it) }
        camera.capture(panoramaToken)
    }

    private fun clearFrames() {
        panoramaToken++
        pendingCaptures = 0
        capturedFrames.clear()
        sensorTracker.coverage.resetTo(emptyList())
    }

    private fun stopRecording() {
        state = State.IDLE
        waitingForCameraLock = false
        camera.setLocked(false)
        updateUi()
    }

    private fun resetPanorama() {
        clearFrames()
        stopRecording()
    }

    private fun finishAndStitch() {
        if (state == State.STITCHING) return
        state = State.STITCHING
        updateUi()
        showProgress(0, "Son kare bekleniyor...")

        lifecycleScope.launch {
            var done = false
            try {
                // "Birleştir"e basıldığında hâlâ işlenen son kare kaybolmasın.
                withTimeoutOrNull(3_000) { while (pendingCaptures > 0) delay(50) }
                val message = stitchAndSave(capturedFrames.toList())
                toast(message)
                done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Bellek yetersiz", e)
                toast("Bellek yetersiz. Daha az kareyle tekrar deneyin.")
            } catch (e: Exception) {
                Log.e(TAG, "Birleştirme hatası", e)
                toast("Birleştirme hatası: ${e.message}")
            }
            // Hata olduysa kareler korunur; kullanıcı yeniden deneyebilir.
            if (done) resetPanorama() else stopRecording()
        }
    }

    private suspend fun stitchAndSave(frames: List<CapturedFrame>): String {
        val panorama: Bitmap = engine.stitch(frames, focalNormalized) { pct, msg ->
            runOnUiThread { showProgress(pct, msg) }
        }
        try {
            val w = panorama.width
            val h = panorama.height
            showProgress(98, "Galeriye kaydediliyor...")
            val (_, format) = withContext(Dispatchers.IO) {
                MediaSaver.savePanorama(applicationContext, panorama, settings.preferHeic)
            }
            val mp = w.toLong() * h / 1_000_000.0
            return "Kaydedildi! $w×$h px (${"%.1f".format(mp)} MP) [$format] → DCIM/Pano001"
        } finally {
            panorama.recycle()
        }
    }

    // --- Arayüz ---

    private fun showProgress(percent: Int, message: String) {
        binding.stitchProgress.progress = percent
        binding.tvProgressText.text = message
    }

    private fun updateUi() {
        val count = capturedFrames.size
        binding.progressOverlay.isVisible = state == State.STITCHING
        binding.btnCapture.text = if (state == State.RECORDING) "EK KARE ÇEK" else "PANORAMA BAŞLAT"
        binding.btnCancel.visibility = if (state == State.RECORDING || count > 0) View.VISIBLE else View.GONE
        binding.btnFinish.isVisible = count >= 2
        binding.btnCapture.isEnabled = state != State.STITCHING && !waitingForCameraLock
        binding.btnCancel.isEnabled = state != State.STITCHING
        binding.btnFinish.isEnabled = state != State.STITCHING
        binding.btnSettings.isEnabled = state == State.IDLE
        if (state == State.IDLE) {
            binding.tvGuideStatus.text = if (count >= 2) {
                "$count kare hazır: Birleştir'e dokunun veya yeniden başlatın"
            } else {
                "Çekime başlamak için Başlat'a dokunun"
            }
        }
        binding.tvFrameCount.text = "Çekilen Kare: $count | Tahmini: ${estimatedWidth(count)} px genişlik"
    }

    private fun estimatedWidth(count: Int): Int {
        // Dik tutulan karenin genişliği, sensör çıktısının kısa kenarıdır.
        val width = frameSize?.let { minOf(it.width, it.height) } ?: return 0
        if (count == 0) return 0
        val sweep = Math.toRadians(sensorTracker.coverage.sweepDeg().toDouble())
        return (width + sweep * focalNormalized * width).roundToInt()
    }

    private fun configurePreviewTransform(viewWidth: Int, viewHeight: Int) {
        val stream = previewSize ?: return
        if (viewWidth == 0 || viewHeight == 0) return
        val displayDegrees = when (binding.previewView.display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rotation = (sensorOrientation - displayDegrees + 360) % 360
        val swapped = rotation == 90 || rotation == 270
        val bufferWidth = if (swapped) stream.height.toFloat() else stream.width.toFloat()
        val bufferHeight = if (swapped) stream.width.toFloat() else stream.height.toFloat()
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, bufferWidth, bufferHeight)
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())

        val transform = Matrix()
        transform.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(viewWidth / bufferWidth, viewHeight / bufferHeight)
        transform.postScale(scale, scale, centerX, centerY)
        transform.postRotate(rotation.toFloat(), centerX, centerY)
        binding.previewView.setTransform(transform)
    }

    private fun loadSettings(): AppSettings {
        val preferences = getSharedPreferences(PREFS, MODE_PRIVATE)
        return AppSettings(
            overlapPercent = preferences.getInt("overlap", DEFAULT_OVERLAP_PERCENT).coerceIn(30, 60),
            maxFrames = preferences.getInt("max_frames", DEFAULT_MAX_FRAMES).coerceIn(10, 20),
            maxTiltDegrees = preferences.getInt("tilt", DEFAULT_MAX_TILT_DEG).coerceIn(5, 15),
            detailedGuides = preferences.getBoolean("detailed_guides", true),
            showGuides = preferences.getBoolean("show_guides", true),
            preferHeic = preferences.getBoolean("prefer_heic", true)
        )
    }

    private fun saveSettings(updated: AppSettings) {
        settings = updated
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putInt("overlap", settings.overlapPercent)
            .putInt("max_frames", settings.maxFrames)
            .putInt("tilt", settings.maxTiltDegrees)
            .putBoolean("detailed_guides", settings.detailedGuides)
            .putBoolean("show_guides", settings.showGuides)
            .putBoolean("prefer_heic", settings.preferHeic)
            .apply()
        applySettings()
    }

    private fun applySettings() {
        binding.panoramaGuide.configure(settings.showGuides, settings.detailedGuides)
        binding.btnSettings.text = "Ayarlar · ${if (settings.preferHeic) "HEIC" else "JPEG"}"
        val fov = Math.toDegrees(2 * atan(0.5 / focalNormalized)).toFloat()
        stepAngleDeg = fov * (1f - settings.overlapPercent / 100f)
        binding.panoramaGuide.update(
            CameraPose(0f, 0f, 0f),
            sensorTracker.coverage.outsideDeg(),
            stepAngleDeg,
            focalNormalized,
            false
        )
        updateUi()
    }

    private fun showSettingsDialog() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun addLabel(text: String): TextView = TextView(this).also {
            it.text = text
            it.textSize = 14f
            it.setPadding(0, dp(12), 0, dp(4))
            content.addView(it)
        }

        var overlap = settings.overlapPercent
        val overlapLabel = addLabel("Kare örtüşmesi: $overlap%")
        content.addView(SeekBar(this).apply {
            max = 30
            progress = overlap - 30
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    overlap = progress + 30
                    overlapLabel.text = "Kare örtüşmesi: $overlap%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })

        fun spinner(label: String, choices: List<String>, selected: Int): Spinner {
            addLabel(label)
            return Spinner(this).apply {
                adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_item,
                    choices
                ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                setSelection(selected)
                content.addView(this)
            }
        }
        val frameOptions = listOf(10, 15, 20)
        val frameSpinner = spinner(
            "En fazla kare",
            frameOptions.map { "$it kare" },
            frameOptions.indexOf(settings.maxFrames).coerceAtLeast(0)
        )
        val tiltOptions = listOf(5, 8, 10, 15)
        val tiltSpinner = spinner(
            "Otomatik çekim için en fazla eğim",
            tiltOptions.map { "$it°" },
            tiltOptions.indexOf(settings.maxTiltDegrees).coerceAtLeast(0)
        )
        fun toggle(label: String, checked: Boolean): Switch =
            Switch(this).apply {
                text = label
                isChecked = checked
                setPadding(0, dp(8), 0, dp(8))
                content.addView(this)
            }
        val showGuides = toggle("Çekim kılavuzlarını göster", settings.showGuides)
        val detailedGuides = toggle("Ayrıntılı derece çizgileri", settings.detailedGuides)
        val preferHeic = toggle("HEIC kullan (uygun değilse JPEG)", settings.preferHeic)
        addLabel("Daha fazla örtüşme hizalamayı kolaylaştırır; daha az örtüşme daha geniş panorama sağlar.")

        val scrollView = ScrollView(this).apply { addView(content) }
        AlertDialog.Builder(this)
            .setTitle("Pano001 ayarları")
            .setView(scrollView)
            .setNegativeButton("Vazgeç", null)
            .setPositiveButton("Kaydet") { _, _ ->
                saveSettings(
                    AppSettings(
                        overlapPercent = overlap,
                        maxFrames = frameOptions[frameSpinner.selectedItemPosition],
                        maxTiltDegrees = tiltOptions[tiltSpinner.selectedItemPosition],
                        detailedGuides = detailedGuides.isChecked,
                        showGuides = showGuides.isChecked,
                        preferHeic = preferHeic.isChecked
                    )
                )
            }
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private data class AppSettings(
        val overlapPercent: Int = DEFAULT_OVERLAP_PERCENT,
        val maxFrames: Int = DEFAULT_MAX_FRAMES,
        val maxTiltDegrees: Int = DEFAULT_MAX_TILT_DEG,
        val detailedGuides: Boolean = true,
        val showGuides: Boolean = true,
        val preferHeic: Boolean = true
    )
}
