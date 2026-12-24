package com.reactivesticker.live

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Pindai Wajah ala Face ID: layar kamera dengan bingkai oval,
 * pengguna memfoto tiap ekspresi satu-satu, sticker ekspresi itu
 * menyala di layar saat pose cocok, dan rata-rata blendshape
 * jepretan dikunci sebagai template pribadi (angka lokal saja,
 * foto tidak disimpan/dikirim). Deteksi LIVE sesudahnya
 * membandingkan wajah dengan contoh pribadi ini.
 */
class FaceScanActivity : Activity(), LifecycleOwner {

    private val registry = LifecycleRegistry(this)
    override fun getLifecycle(): Lifecycle = registry

    private data class Step(
        val expression: Expression,
        val instruction: String,
        val candidate: CameraCandidate?
    )

    private var steps = listOf(
        Step(Expression.IDLE, "Wajah netral, santai saja", null),
        Step(
            Expression.SPEAKING, "Mulut seperti sedang bicara",
            null
        ),
        Step(
            Expression.BLINK, "Kedip: pejamkan mata sebentar",
            null
        ),
        Step(
            Expression.HAPPY, "Senyum seperti biasa",
            CameraCandidate.HAPPY
        ),
        Step(Expression.EXCITED, "Semangat, senyum lebar", null),
        Step(
            Expression.LAUGHING, "Tertawa lebar",
            CameraCandidate.LAUGHING
        ),
        Step(Expression.SMUG, "Senyum sombong sebelah", null),
        Step(
            Expression.SURPRISED, "Kaget: mata lebar, mulut terbuka",
            CameraCandidate.SURPRISED
        ),
        Step(
            Expression.SHOCKED, "Syok: melotot, mulut menganga",
            CameraCandidate.SHOCKED
        ),
        Step(Expression.STUNNED, "Tercengang, mulut sedikit terbuka", null),
        Step(
            Expression.SAD, "Sedih: alis naik, mulut turun",
            CameraCandidate.SAD
        ),
        Step(Expression.CRYING, "Menangis, mulut bergetar", null),
        Step(
            Expression.ANGRY, "Marah: alis turun, tatapan tajam",
            CameraCandidate.ANGRY
        ),
        Step(Expression.POUT, "Manyun, bibir maju", null),
        Step(Expression.SHY, "Malu-malu, senyum tipis", null),
        Step(Expression.EMBARRASSED, "Canggung, senyum kaku", null),
        Step(
            Expression.CONFUSED, "Bingung: satu alis naik",
            CameraCandidate.CONFUSED
        ),
        Step(Expression.BORED, "Bosan, wajah datar lemas", null),
        Step(Expression.TIRED, "Capek, mata sayu", null),
        Step(
            Expression.SLEEPY, "Ngantuk: mata hampir tertutup",
            CameraCandidate.SLEEPY
        ),
        Step(Expression.DIZZY, "Pusing, mata menyipit miring", null)
    )

    private var stepIndex = 0
    private var captured = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var landmarker: FaceLandmarker? = null
    private var usedCpuFallback = false
    private var rgbaBuffer: ByteBuffer? = null
    private var lastTimestampMs = 0L
    private val recent = ArrayDeque<Map<String, Float>>()
    private var stableSinceMs = 0L
    private var lastCaptureMs = 0L
    private val engine = ExpressionAnalysisEngine()

    private lateinit var instructionText: TextView
    private lateinit var guideText: TextView
    private lateinit var progressText: TextView
    private lateinit var stickerView: ImageView
    private lateinit var guideView: GuideView

    private inner class GuideView : View(this) {
        var stateColor: Int = Color.rgb(255, 90, 90)
        var progress: Float = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val ovalW = w * 0.72f
            val ovalH = ovalW * 1.28f
            val left = (w - ovalW) / 2f
            val top = h * 0.16f
            val rect = RectF(left, top, left + ovalW, top + ovalH)
            paint.color = Color.argb(90, 0, 0, 0)
            canvas.drawOval(rect, paint)
            paint.color = stateColor
            if (progress > 0f) {
                canvas.drawArc(
                    rect, -90f, 360f * progress, false, paint
                )
            } else {
                canvas.drawOval(rect, paint)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        // Kamera tidak bisa dipakai dua proses sekaligus: overlay
        // dimatikan selama pindai, pengguna menyalakan lagi sesudahnya.
        stopService(Intent(this, OverlayService::class.java))
        engine.baseline = Settings.blendshapeBaseline(this)
        // Mode LOCK: satu sticker target dari tab Avatar.
        val target = Expression.fromName(
            intent.getStringExtra("target_expression")
        )
        // Selalu satu sticker saja per pindai (permintaan user
        // 2026-12-23): mencegah bug dan template wajah lain
        // tertimpa/tertabrak. Tanpa target, default Idle 1 saja.
        val effectiveTarget = target ?: Expression.IDLE
        steps = steps.filter { it.expression == effectiveTarget }
            .ifEmpty {
                listOf(
                    Step(
                        effectiveTarget,
                        "Buat ekspresi untuk ${effectiveTarget.label}",
                        null
                    )
                )
            }
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
        }
        showStep()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (grantResults.firstOrNull() ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            guideText.text =
                "Izin kamera ditolak. Aktifkan izin kamera Voxora " +
                    "di Pengaturan HP, lalu buka lagi Pindai Wajah."
        }
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        val preview = PreviewView(this)
        preview.scaleType = PreviewView.ScaleType.FILL_CENTER
        root.addView(
            preview,
            FrameLayout.LayoutParams(-1, -1)
        )
        preview.tag = "preview"

        guideView = GuideView()
        root.addView(guideView, FrameLayout.LayoutParams(-1, -1))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(8))
        }
        instructionText = TextView(this).apply {
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        guideText = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(255, 220, 130))
            gravity = Gravity.CENTER
        }
        progressText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(190, 200, 215))
            gravity = Gravity.CENTER
        }
        top.addView(instructionText)
        top.addView(guideText)
        top.addView(progressText)
        root.addView(
            top,
            FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        )

        stickerView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 0.35f
        }
        root.addView(
            stickerView,
            FrameLayout.LayoutParams(
                dp(130), dp(130),
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(96)
                marginEnd = dp(16)
            }
        )

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(18))
        }
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            textSize = 16f
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(
                0, dp(56), 1f
            ).apply { marginStart = dp(4); marginEnd = dp(4) }
        }
        buttons.addView(btn("Lewati") { nextStep() })
        buttons.addView(btn("Foto sekarang") { capture(manual = true) })
        buttons.addView(btn("Selesai") { finishScan() })
        root.addView(
            buttons,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        )
        setContentView(root)
    }

    private fun showStep() {
        if (stepIndex >= steps.size) {
            finishScan()
            return
        }
        val step = steps[stepIndex]
        instructionText.text = if (steps.size == 1) {
            "Kunci wajah ke ${step.expression.label}: " +
                step.instruction
        } else {
            "${stepIndex + 1}/${steps.size} — ${step.instruction}"
        }
        progressText.text =
            "Tahan pose di dalam bingkai, jepret otomatis. " +
                "Sticker menyala penuh saat pose cocok."
        stickerView.setImageBitmap(
            Expression.fallbackChain(step.expression)
                .firstNotNullOfOrNull {
                    ExpressionStore.loadBitmap(this, it)
                }
        )
        stickerView.alpha = 0.35f
        stableSinceMs = 0L
        guideView.progress = 0f
        guideView.invalidate()
    }

    private fun nextStep() {
        stepIndex++
        recent.clear()
        showStep()
    }

    private fun finishScan() {
        Toast.makeText(
            this,
            "Pindai selesai: $captured ekspresi terkunci. " +
                "Nyalakan overlay lagi untuk LIVE.",
            Toast.LENGTH_LONG
        ).show()
        finish()
    }

    private fun capture(manual: Boolean) {
        if (stepIndex >= steps.size) return
        if (recent.size < 5) {
            if (manual) {
                Toast.makeText(
                    this, "Wajah belum terbaca jelas, " +
                        "posisikan di dalam bingkai dulu.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureMs < 800L) return
        lastCaptureMs = now
        val step = steps[stepIndex]
        val sums = HashMap<String, Float>()
        for (frame in recent) {
            for ((k, v) in frame) sums[k] = (sums[k] ?: 0f) + v
        }
        val avg = sums.mapValues { it.value / recent.size }
        Settings.saveFaceTemplate(this, step.expression.name, avg)
        if (step.expression == Expression.IDLE) {
            Settings.saveBlendshapeBaseline(this, avg)
            engine.baseline = avg
        }
        captured++
        stickerView.alpha = 1f
        guideView.stateColor = Color.rgb(80, 255, 160)
        guideView.progress = 1f
        guideView.invalidate()
        try {
            val vibrator = getSystemService(Vibrator::class.java)
            vibrator?.vibrate(
                VibrationEffect.createOneShot(
                    60, VibrationEffect.DEFAULT_AMPLITUDE
                )
            )
        } catch (_: Exception) {}
        Toast.makeText(
            this, "${step.expression.label} terkunci ✓",
            Toast.LENGTH_SHORT
        ).show()
        mainHandler.postDelayed({ nextStep() }, 700)
    }

    private fun startCamera() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val previewView = window.decorView
                    .findViewWithTag<PreviewView>("preview")
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                    )
                    .setOutputImageFormat(
                        ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
                    )
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    analyze(proxy)
                }
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview, analysis
                )
            } catch (e: Exception) {
                guideText.text = "Kamera gagal dibuka: ${e.message}"
            }
        }, { runnable -> mainHandler.post(runnable) })
    }

    private fun createLandmarker(delegate: Delegate): FaceLandmarker {
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(
                BaseOptions.builder()
                    .setModelAssetPath("face_landmarker.task")
                    .setDelegate(delegate)
                    .build()
            )
            .setRunningMode(RunningMode.VIDEO)
            .setNumFaces(1)
            .setOutputFaceBlendshapes(true)
            .setMinFaceDetectionConfidence(0.45f)
            .setMinFacePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        return FaceLandmarker.createFromOptions(this, options)
    }

    private fun analyze(proxy: ImageProxy) {
        try {
            val marker = landmarker ?: try {
                createLandmarker(Delegate.GPU).also { landmarker = it }
            } catch (e: Exception) {
                usedCpuFallback = true
                createLandmarker(Delegate.CPU).also { landmarker = it }
            }
            val rgba = proxyToByteBuffer(proxy) ?: return
            var ts = SystemClock.elapsedRealtime()
            if (ts <= lastTimestampMs) ts = lastTimestampMs + 1
            lastTimestampMs = ts
            val result = try {
                val mpImage = ByteBufferImageBuilder(
                    rgba, proxy.width, proxy.height,
                    MPImage.IMAGE_FORMAT_RGBA
                ).build()
                try {
                    marker.detectForVideo(
                        mpImage,
                        ImageProcessingOptions.builder()
                            .setRotationDegrees(
                                proxy.imageInfo.rotationDegrees
                            )
                            .build(),
                        ts
                    )
                } finally {
                    try { mpImage.close() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                if (!usedCpuFallback) {
                    usedCpuFallback = true
                    try { landmarker?.close() } catch (_: Exception) {}
                    landmarker = null
                }
                return
            }
            val landmarks = result.faceLandmarks().firstOrNull()
            val blendshapes = result.faceBlendshapes()
                .orElse(null)?.firstOrNull()
                ?.associate { it.categoryName() to it.score() }
                ?: emptyMap()
            mainHandler.post { onFace(landmarks, blendshapes) }
        } catch (_: Exception) {
        } finally {
            try { proxy.close() } catch (_: Exception) {}
        }
    }

    private fun onFace(
        landmarks: List<com.google.mediapipe.tasks.components
            .containers.NormalizedLandmark>?,
        blendshapes: Map<String, Float>
    ) {
        if (stepIndex >= steps.size) return
        if (landmarks == null || blendshapes.isEmpty()) {
            guideView.stateColor = Color.rgb(255, 90, 90)
            guideView.progress = 0f
            guideView.invalidate()
            guideText.text = "Wajah belum terlihat"
            stableSinceMs = 0L
            recent.clear()
            return
        }
        var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
        for (lm in landmarks) {
            minX = minOf(minX, lm.x()); maxX = maxOf(maxX, lm.x())
            minY = minOf(minY, lm.y()); maxY = maxOf(maxY, lm.y())
        }
        val faceW = maxX - minX
        val centerX = (minX + maxX) / 2f
        val centerY = (minY + maxY) / 2f
        val hint: String?
        when {
            faceW < 0.28f -> hint = "Dekatkan wajah ke kamera"
            faceW > 0.80f -> hint = "Jauhkan wajah sedikit"
            abs(centerX - 0.5f) > 0.20f ||
                abs(centerY - 0.45f) > 0.22f ->
                hint = "Geser wajah ke tengah bingkai"
            else -> hint = null
        }
        recent.addLast(blendshapes)
        while (recent.size > 20) recent.removeFirst()

        // Sticker menyala penuh saat pose cocok dengan target.
        val step = steps[stepIndex]
        val candidate = step.candidate
        val poseOk = if (candidate == null) {
            hint == null
        } else {
            val scores = engine.rawScores(
                ExpressionAnalysisEngine.Sample(
                    nowMs = SystemClock.elapsedRealtime(),
                    facePresent = true,
                    blendshapes = blendshapes
                )
            )
            (scores[candidate] ?: 0f) >= 0.30f
        }
        stickerView.alpha = if (poseOk && hint == null) 1f else 0.35f

        if (hint != null) {
            guideView.stateColor = Color.rgb(255, 200, 80)
            guideView.progress = 0f
            guideText.text = hint
            stableSinceMs = 0L
        } else if (!poseOk) {
            guideView.stateColor = Color.rgb(255, 200, 80)
            guideView.progress = 0f
            guideText.text = "Posisi pas, sekarang buat ekspresinya"
            stableSinceMs = 0L
        } else {
            val now = SystemClock.elapsedRealtime()
            if (stableSinceMs == 0L) stableSinceMs = now
            val held = now - stableSinceMs
            guideView.stateColor = Color.rgb(80, 255, 160)
            guideView.progress = (held / 900f).coerceIn(0f, 1f)
            guideText.text = "Bagus, tahan…"
            if (held >= 900L && recent.size >= 10) {
                stableSinceMs = 0L
                capture(manual = false)
            }
        }
        guideView.invalidate()
    }

    /** ByteBuffer RGBA dipakai ulang; bitmap terbukti di-recycle. */
    private fun proxyToByteBuffer(proxy: ImageProxy): ByteBuffer? {
        val plane = proxy.planes.firstOrNull() ?: return null
        if (plane.pixelStride != 4) return null
        val rowBytes = proxy.width * 4
        val needed = rowBytes * proxy.height
        val out = rgbaBuffer?.takeIf { it.capacity() >= needed }
            ?: ByteBuffer.allocateDirect(needed)
                .order(ByteOrder.nativeOrder())
                .also { rgbaBuffer = it }
        val src = plane.buffer.duplicate()
        out.clear()
        if (plane.rowStride == rowBytes) {
            src.position(0)
            src.limit(minOf(needed, src.capacity()))
            out.put(src)
        } else {
            val row = ByteArray(rowBytes)
            for (y in 0 until proxy.height) {
                src.position(y * plane.rowStride)
                src.get(row, 0, rowBytes)
                out.put(row)
            }
        }
        out.flip()
        return out
    }

    override fun onDestroy() {
        try {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        } catch (_: Exception) {}
        executor.execute {
            try { landmarker?.close() } catch (_: Exception) {}
        }
        executor.shutdown()
        super.onDestroy()
    }
}
