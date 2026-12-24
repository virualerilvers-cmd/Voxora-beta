package com.reactivesticker.live

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Display
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Camera Expression Detection — Full Tracking 2.0 (2026-12-23).
 *
 * Pipeline baru menggantikan Camera2 manual + YUV MediaImageBuilder
 * 640x480 ~10 fps yang dicurigai jadi sumber kegagalan deteksi di
 * perangkat user (root cause A/B belum terbukti, jalur lama
 * dipertahankan hanya di layar diagnosis):
 *
 * - MediaPipe tasks-vision 1.5.0 (terbaru), model FaceMesh-V2
 *   terbundel yang sama (478 landmark + 52 blendshape + matriks
 *   transformasi wajah), GPU delegate dengan fallback CPU sekali
 *   bila inference GPU gagal.
 * - CameraX ImageAnalysis RGBA_8888 target 1280x720,
 *   STRATEGY_KEEP_ONLY_LATEST (frame basi dibuang, tidak antre),
 *   rotasi resmi dari CameraX (rotationDegrees per frame) dan
 *   targetRotation mengikuti rotasi display (portrait/landscape
 *   gaming), konversi ByteBuffer RGBA dipakai ulang.
 * - Mode VIDEO sinkron di thread analisis khusus: tidak ada frame
 *   async yang bocor/tidak ditutup, tidak ada flag analyzing yang
 *   bisa terkunci, ByteBuffer dipakai ulang dengan aman karena
 *   inference selesai sebelum frame berikutnya. Target sampai
 *   ~30 fps, interval adaptif melambat sendiri bila latency
 *   inference tinggi (perangkat panas/lambat).
 * - Blendshape dihaluskan OneEuro filter (eyeBlink mentah agar
 *   kedipan tidak tertelan smoothing), head pose dari matriks
 *   transformasi + landmark, kalibrasi 30 frame.
 * - Lifecycle guard generasi: start/stop beruntun tidak bisa
 *   menutup landmarker/kamera sesi baru, callback sesi lama
 *   diabaikan, landmarker dibuat/ditutup di thread analisis
 *   (bukan main thread), kamera di-bind/unbind di main thread.
 *
 * Privasi: frame lokal di memori, tidak disimpan/diunggah.
 * Kamera dipakai aplikasi lain (mis. TikTok) -> status jelas,
 * Voice/Manual tetap jalan, tidak crash.
 */
class CameraExpressionDetector(private val context: Context) :
    LifecycleOwner {

    @Volatile var sensitivity: Int = 55
    @Volatile var holdMs: Int = 800
    @Volatile var baseline: Map<String, Float> = emptyMap()
    @Volatile var templates: Map<String, Map<String, Float>> =
        emptyMap()
    private var templateCandidateName: String? = null
    private var templateCandidateSinceMs: Long = 0L
    /** Fleksibilitas pengguna (2.1): target FPS analisis 10..60. */
    @Volatile var targetFps: Int = 30
    /** Resolusi analisis "640x480"/"1280x720"/"1920x1080". */
    @Volatile var resolution: String = "1280x720"
    /** "Otomatis" = GPU fallback CPU; "CPU saja" = paksa CPU. */
    @Volatile var delegateMode: String = "Otomatis"
    /** Kekuatan smoothing blendshape 0..100. */
    @Volatile var smoothingStrength: Int = 50

    private val engine = ExpressionAnalysisEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    @Volatile private var running = false

    // Per sesi (diganti tiap start agar stop/start tidak race).
    @Volatile private var registry: LifecycleRegistry =
        LifecycleRegistry(this)
    // Lifecycle 2.10: getLifecycle() fungsi eksplisit, bukan properti.
    override fun getLifecycle(): Lifecycle = registry
    @Volatile private var executor: ExecutorService? = null
    @Volatile private var landmarker: FaceLandmarker? = null
    @Volatile private var analysis: ImageAnalysis? = null
    @Volatile private var usingGpu = false
    @Volatile private var gpuFallbackDone = false

    // State analisis (hanya disentuh thread analisis).
    // Buffer RGBA dipakai ulang. BUKAN Bitmap: MPImage.close()
    // me-recycle bitmap yang diberikan ke BitmapImageBuilder
    // (terbukti di HP user 2026-12-23: frame pertama berhasil,
    // frame berikutnya "copyPixelsFromBuffer called on recycled
    // bitmap", Frames macet di 1). ByteBuffer tidak di-recycle.
    private var rgbaBuffer: ByteBuffer? = null
    private var lastAnalyzeMs = 0L
    private var lastTimestampMs = 0L
    private var targetIntervalMs = 33L
    private var latencyEmaMs = 0.0
    private var consecutiveFaceFrames = 0
    private var lostSinceMs = 0L
    private var everAcquired = false
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0
    private var frameQualityCounter = 0
    @Volatile private var lastFrameQualityGood = true
    private var calibrationSamples = 0
    private val calibrationSums = HashMap<String, Float>()
    private val calibrationSumsSq = HashMap<String, Float>()
    private val blendshapeFilters = HashMap<String, OneEuroFilter>()
    private var lastDisplayRotation = -1

    fun isRunning(): Boolean = running

    fun start() {
        if (running) return
        running = true
        val gen = generation.incrementAndGet()
        gpuFallbackDone = false
        consecutiveFaceFrames = 0
        lostSinceMs = 0L
        everAcquired = false
        lastAnalyzeMs = 0L
        lastTimestampMs = 0L
        targetIntervalMs = baseIntervalMs()
        latencyEmaMs = 0.0
        calibrationSamples = 0
        calibrationSums.clear()
        calibrationSumsSq.clear()
        blendshapeFilters.clear()
        lastDisplayRotation = -1
        AppState.faceAcquired = false
        AppState.faceLostCount = 0
        AppState.faceAcquisitionState = "Camera Initializing"
        AppState.cameraOpenState = "Opening"
        AppState.modelError = ""
        AppState.cameraStatus = "Kamera: memulai MediaPipe Full Tracking…"

        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "voxora-camera-analysis").apply { isDaemon = true }
        }
        executor = exec
        // Landmarker dibuat di thread analisis, bukan main thread:
        // inisialisasi GPU tidak boleh membekukan UI/service.
        exec.execute {
            if (!isCurrent(gen)) return@execute
            engine.reset()
            val marker = try {
                if (delegateMode == "CPU saja") {
                    createLandmarker(Delegate.CPU).also {
                        usingGpu = false
                        AppState.cameraDelegate = "CPU (dipilih pengguna)"
                    }
                } else {
                    createLandmarker(Delegate.GPU).also {
                        usingGpu = true
                        AppState.cameraDelegate = "GPU"
                    }
                }
            } catch (gpuError: Exception) {
                try {
                    createLandmarker(Delegate.CPU).also {
                        usingGpu = false
                        AppState.cameraDelegate =
                            "CPU (GPU tidak tersedia: ${gpuError.message})"
                    }
                } catch (e: Exception) {
                    fail(
                        gen,
                        "Model MediaPipe gagal dimuat (${e.message}). " +
                            "Voice Detection dan Manual tetap berjalan."
                    )
                    return@execute
                }
            }
            if (!isCurrent(gen)) {
                try { marker.close() } catch (_: Exception) {}
                return@execute
            }
            landmarker = marker
            mainHandler.post { bindCamera(gen, exec) }
        }
    }

    private fun isCurrent(gen: Int): Boolean =
        running && generation.get() == gen

    /** Bind CameraX di main thread dengan lifecycle manual sesi ini. */
    private fun bindCamera(gen: Int, exec: ExecutorService) {
        if (!isCurrent(gen)) return
        val reg = LifecycleRegistry(this)
        registry = reg
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!isCurrent(gen)) return@addListener
            try {
                val provider = future.get()
                val selector = CameraSelector.Builder()
                    .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                    .build()
                val targetSize = when (resolution) {
                    "640x480" -> Size(640, 480)
                    "1920x1080" -> Size(1920, 1080)
                    else -> Size(1280, 720)
                }
                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            targetSize,
                            ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .setAspectRatioStrategy(
                        AspectRatioStrategy
                            .RATIO_16_9_FALLBACK_AUTO_STRATEGY
                    )
                    .build()
                val useCase = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setOutputImageFormat(
                        ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
                    )
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                    )
                    .build()
                useCase.setAnalyzer(exec) { proxy ->
                    analyze(proxy, gen)
                }
                analysis = useCase
                reg.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                reg.handleLifecycleEvent(Lifecycle.Event.ON_START)
                reg.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                provider.bindToLifecycle(this, selector, useCase)
                AppState.cameraOpenState = "Open"
                AppState.faceAcquisitionState = "Searching Face"
                AppState.cameraStatus =
                    "Kamera aktif (Full Tracking lokal, tidak " +
                        "disimpan); mencari wajah…"
            } catch (e: Exception) {
                fail(gen, cameraBusyMessage(e))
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
            .setOutputFacialTransformationMatrixes(true)
            .setMinFaceDetectionConfidence(0.45f)
            .setMinFacePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        return FaceLandmarker.createFromOptions(context, options)
    }

    private fun cameraBusyMessage(e: Exception? = null): String =
        "Kamera sedang tidak tersedia (mungkin dipakai aplikasi lain " +
            "seperti TikTok" +
            (e?.message?.let { ": $it" } ?: "") +
            "). Voice Detection dan Manual tetap berjalan."

    /** Kegagalan sesi: status jujur + bersihkan sesi itu saja. */
    private fun fail(gen: Int, message: String) {
        if (generation.get() != gen) return
        AppState.faceAcquisitionState = "Camera Error"
        AppState.cameraOpenState = "Closed"
        AppState.faceAcquired = false
        AppState.cameraProblemSource = "Kamera: $message"
        AppState.cameraStatus = message
        AppState.cameraExpressionName = null
        AppState.cameraFacePresent = false
        stopInternal(gen)
    }

    fun stop() {
        val gen = generation.incrementAndGet()
        running = false
        AppState.cameraStatus = "Kamera mati"
        AppState.cameraExpressionName = null
        AppState.cameraFacePresent = false
        AppState.cameraFramesProcessed = 0L
        AppState.faceAcquisitionState = "Camera Initializing"
        AppState.cameraOpenState = "Closed"
        AppState.faceAcquired = false
        AppState.cameraFps = 0f
        AppState.cameraSmileProb = -1f
        AppState.cameraEyeOpenProb = -1f
        AppState.cameraConfidence = 0f
        AppState.cameraStability = 0f
        AppState.cameraCandidateName = null
        AppState.cameraLatencyMs = -1L
        AppState.cameraLandmarkCount = 0
        AppState.blendshapeText = ""
        AppState.expressionScoresText = ""
        stopInternal(gen - 1)
    }

    /**
     * Bersihkan sesi [gen]: unbind + lifecycle destroy di main
     * thread, landmarker ditutup di thread analisisnya sendiri
     * setelah frame yang sedang berjalan selesai (tidak ada
     * penutupan native di tengah inference).
     */
    private fun stopInternal(gen: Int) {
        if (generation.get() == gen) {
            running = false
            generation.incrementAndGet()
        }
        val useCase = analysis
        val reg = registry
        val exec = executor
        val marker = landmarker
        analysis = null
        executor = null
        landmarker = null
        mainHandler.post {
            try {
                if (useCase != null) {
                    // Non-blocking: .get() di main thread bisa ANR
                    // bila inisialisasi provider belum selesai.
                    val future =
                        ProcessCameraProvider.getInstance(context)
                    future.addListener({
                        try { future.get().unbind(useCase) }
                        catch (_: Exception) {}
                    }, { runnable -> mainHandler.post(runnable) })
                }
            } catch (_: Exception) {}
            try {
                if (reg.currentState != Lifecycle.State.DESTROYED) {
                    reg.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                }
            } catch (_: Exception) {}
        }
        if (exec != null) {
            exec.execute {
                try { marker?.close() } catch (_: Exception) {}
                engine.reset()
            }
            exec.shutdown()
        } else {
            try { marker?.close() } catch (_: Exception) {}
        }
        calibrationSamples = 0
        calibrationSums.clear()
        calibrationSumsSq.clear()
    }

    private fun analyze(proxy: ImageProxy, gen: Int) {
        try {
            if (!isCurrent(gen)) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalyzeMs < targetIntervalMs) return
            val marker = landmarker ?: return
            lastAnalyzeMs = now
            updateTargetRotation()
            assessFrameQuality(proxy)
            val rgba = proxyToByteBuffer(proxy) ?: return
            val rotation = proxy.imageInfo.rotationDegrees
            AppState.cameraInputResolution =
                "${proxy.width}x${proxy.height} RGBA_8888 " +
                    "rotasi $rotation° CameraX"
            // Timestamp VIDEO harus monoton naik.
            var ts = now
            if (ts <= lastTimestampMs) ts = lastTimestampMs + 1
            lastTimestampMs = ts
            val started = SystemClock.elapsedRealtime()
            val result = try {
                val mpImage = ByteBufferImageBuilder(
                    rgba, proxy.width, proxy.height,
                    MPImage.IMAGE_FORMAT_RGBA
                ).build()
                try {
                    marker.detectForVideo(
                        mpImage,
                        ImageProcessingOptions.builder()
                            .setRotationDegrees(rotation)
                            .build(),
                        ts
                    )
                } finally {
                    try { mpImage.close() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                onInferenceError(gen, e)
                return
            }
            val latency = SystemClock.elapsedRealtime() - started
            adaptInterval(latency)
            if (!isCurrent(gen)) return
            onResult(result, latency)
        } catch (e: Exception) {
            AppState.detectionError = "Analisis frame: ${e.message}"
            AppState.cameraProblemSource =
                "Frame Processing: ${e.message}"
        } finally {
            // Setiap frame ditutup di semua jalur, termasuk error.
            try { proxy.close() } catch (_: Exception) {}
        }
    }

    private fun baseIntervalMs(): Long =
        (1000L / targetFps.coerceIn(10, 60)).coerceAtLeast(16L)

    /**
     * Interval adaptif: target FPS pilihan pengguna, melambat bila
     * inference lebih berat dari interval target (anti antrean).
     */
    private fun adaptInterval(latencyMs: Long) {
        latencyEmaMs = if (latencyEmaMs == 0.0) latencyMs.toDouble()
        else latencyEmaMs + 0.2 * (latencyMs - latencyEmaMs)
        val base = baseIntervalMs()
        targetIntervalMs = if (latencyEmaMs > base * 1.35) {
            (latencyEmaMs * 1.15).toLong().coerceIn(base, 100L)
        } else base
    }

    /** targetRotation mengikuti display (landscape gaming dsb). */
    private fun updateTargetRotation() {
        try {
            val dm = context.getSystemService(
                Context.DISPLAY_SERVICE
            ) as DisplayManager
            val rotation = dm.getDisplay(Display.DEFAULT_DISPLAY)
                ?.rotation ?: return
            if (rotation != lastDisplayRotation) {
                lastDisplayRotation = rotation
                val useCase = analysis ?: return
                mainHandler.post {
                    try { useCase.targetRotation = rotation }
                    catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * RGBA_8888 -> ByteBuffer direct yang dipakai ulang.
     * Aman dipakai ulang karena mode VIDEO sinkron dan ByteBuffer
     * tidak di-recycle MPImage.close() (bitmap terbukti di-recycle
     * di HP user). Baris berpadding disalin per baris.
     */
    private fun proxyToByteBuffer(proxy: ImageProxy): ByteBuffer? {
        val plane = proxy.planes.firstOrNull() ?: return null
        if (plane.pixelStride != 4) return null
        val w = proxy.width
        val h = proxy.height
        val rowBytes = w * 4
        val needed = rowBytes * h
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
            for (y in 0 until h) {
                src.position(y * plane.rowStride)
                src.get(row, 0, rowBytes)
                out.put(row)
            }
        }
        out.flip()
        return out
    }

    /** Kualitas frame dari sampling RGBA (~1 dari 10 frame). */
    private fun assessFrameQuality(proxy: ImageProxy) {
        frameQualityCounter++
        if (frameQualityCounter % 10 != 0) return
        try {
            val plane = proxy.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            var sum = 0.0
            var grad = 0.0
            var count = 0
            var y = 0
            while (y < proxy.height) {
                var x = 0
                while (x < proxy.width - 8) {
                    val idx = y * rowStride + x * 4
                    val idx2 = idx + 32
                    if (idx2 + 2 < buffer.capacity()) {
                        val v = ((buffer.get(idx).toInt() and 0xFF) +
                            (buffer.get(idx + 1).toInt() and 0xFF) +
                            (buffer.get(idx + 2).toInt() and 0xFF)) / 3
                        val v2 = ((buffer.get(idx2).toInt() and 0xFF) +
                            (buffer.get(idx2 + 1).toInt() and 0xFF) +
                            (buffer.get(idx2 + 2).toInt() and 0xFF)) / 3
                        sum += v
                        grad += abs(v2 - v)
                        count++
                    }
                    x += 16
                }
                y += 16
            }
            if (count == 0) return
            val meanLuma = sum / count
            val meanGrad = grad / count
            lastFrameQualityGood =
                meanLuma in 35.0..225.0 && meanGrad >= 2.0
            AppState.cameraFrameQuality = when {
                meanLuma < 35 -> "⚠ Terlalu gelap (luma ${meanLuma.toInt()})"
                meanLuma > 225 -> "⚠ Terlalu terang (luma ${meanLuma.toInt()})"
                meanGrad < 2.0 -> "⚠ Mungkin blur/kabur"
                else -> "Baik (luma ${meanLuma.toInt()})"
            }
        } catch (_: Exception) {}
    }

    /**
     * Error inference: GPU gagal -> buat ulang landmarker CPU
     * sekali di thread analisis dan lanjut. Error CPU dilaporkan
     * apa adanya, pipeline tidak macet.
     */
    private fun onInferenceError(gen: Int, e: Exception) {
        AppState.modelError = e.message ?: e.toString()
        AppState.detectionError = "MediaPipe: ${e.message}"
        if (usingGpu && !gpuFallbackDone && isCurrent(gen)) {
            gpuFallbackDone = true
            AppState.cameraProblemSource =
                "Delegate Failure: GPU gagal saat inference " +
                    "(${e.message}); beralih ke CPU"
            try { landmarker?.close() } catch (_: Exception) {}
            try {
                landmarker = createLandmarker(Delegate.CPU)
                usingGpu = false
                AppState.cameraDelegate = "CPU (fallback dari GPU)"
                AppState.cameraStatus =
                    "GPU delegate gagal, memakai CPU; mencari wajah…"
                AppState.faceAcquisitionState = "Searching Face"
                lastTimestampMs = 0L
            } catch (cpuError: Exception) {
                fail(
                    gen,
                    "Model MediaPipe gagal di GPU dan CPU " +
                        "(${cpuError.message}). Voice/Manual tetap berjalan."
                )
            }
        } else {
            AppState.cameraProblemSource =
                "Model Processing: ${e.message}"
            AppState.cameraStatus =
                "Deteksi wajah gagal sementara (${e.message}); " +
                    "fallback Voice Detection"
        }
    }

    private fun onResult(
        result: com.google.mediapipe.tasks.vision.facelandmarker
            .FaceLandmarkerResult,
        latencyMs: Long
    ) {
        AppState.cameraFramesProcessed++
        AppState.cameraLastFrameAtMs = System.currentTimeMillis()
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
        fpsWindowFrames++
        if (now - fpsWindowStartMs >= 1000L) {
            AppState.cameraFps =
                fpsWindowFrames * 1000f / (now - fpsWindowStartMs)
            fpsWindowStartMs = now
            fpsWindowFrames = 0
        }
        AppState.cameraLatencyMs = latencyMs
        engine.sensitivity = sensitivity
        engine.holdMs = holdMs
        engine.baseline = baseline
        engine.templates = templates
        val blinkSuppressed = AppState.speaking ||
            (AppState.manualExpressionName != null &&
                now < AppState.manualUntilElapsedMs)
        val landmarks = result.faceLandmarks().firstOrNull()
        val rawBlendshapes = result.faceBlendshapes()
            .orElse(null)?.firstOrNull()
            ?.associate { it.categoryName() to it.score() }
            ?: emptyMap()
        AppState.blendshapeCount = rawBlendshapes.size

        if (landmarks == null || rawBlendshapes.isEmpty()) {
            consecutiveFaceFrames = 0
            if (lostSinceMs == 0L) lostSinceMs = now
            if (everAcquired && now - lostSinceMs >= 1000L) {
                if (AppState.faceAcquired) AppState.faceLostCount++
                AppState.faceAcquired = false
                AppState.faceAcquisitionState = "Face Lost"
                blendshapeFilters.clear()
            } else if (!everAcquired) {
                AppState.faceAcquisitionState = "Searching Face"
            } else if (AppState.faceAcquired) {
                AppState.faceAcquisitionState = "Recovering Face"
            }
            AppState.cameraProblemSource =
                "Model berjalan, frame masuk, wajah belum ditemukan " +
                    "(cek cahaya/jarak/orientasi)"
            AppState.cameraFacePresent = false
            AppState.cameraSmileProb = -1f
            AppState.cameraEyeOpenProb = -1f
            AppState.cameraLandmarkCount = 0
            val r = engine.update(
                ExpressionAnalysisEngine.Sample(
                    nowMs = now, facePresent = false,
                    blinkSuppressed = blinkSuppressed
                )
            )
            publish(r)
            if (r.expression == CameraCandidate.NONE) {
                AppState.cameraStatus =
                    "Kamera aktif: wajah tidak terdeteksi (fallback Voice)"
            }
            return
        }

        lostSinceMs = 0L
        AppState.cameraLastFaceAtMs = System.currentTimeMillis()
        AppState.cameraProblemSource = "Tidak ada masalah"
        consecutiveFaceFrames++
        AppState.faceAcquisitionState = when {
            consecutiveFaceFrames >= 5 -> {
                everAcquired = true
                AppState.faceAcquired = true
                "Face Acquired"
            }
            everAcquired -> "Recovering Face"
            else -> "Face Found ($consecutiveFaceFrames/5)"
        }

        // OneEuro smoothing; eyeBlink mentah agar kedipan utuh.
        // Kekuatan dari pengguna: 0 = sangat responsif,
        // 100 = sangat halus. Default 50 ~ parameter lama.
        val s = smoothingStrength.coerceIn(0, 100) / 100.0
        val minCutoff = 2.6 - s * 2.3
        val beta = 0.055 - s * 0.05
        val blendshapes = rawBlendshapes.mapValues { (name, value) ->
            if (name.startsWith("eyeBlink")) value
            else blendshapeFilters.getOrPut(name) {
                OneEuroFilter(minCutoff, beta)
            }.also {
                it.minCutoffHz = minCutoff
                it.beta = beta
            }.filter(value.toDouble(), now).toFloat()
        }

        AppState.cameraFacePresent = true
        AppState.cameraLandmarkCount = landmarks.size
        AppState.cameraSmileProb =
            avg(blendshapes, "mouthSmileLeft", "mouthSmileRight")
        AppState.cameraEyeOpenProb =
            1f - avg(rawBlendshapes, "eyeBlinkLeft", "eyeBlinkRight")

        // Head pose: landmark mata + matriks transformasi wajah.
        var rollDeg = 0f
        var yawRatio = 0f
        if (landmarks.size > 263) {
            val leftEye = landmarks[33]
            val rightEye = landmarks[263]
            val nose = landmarks[1]
            rollDeg = Math.toDegrees(
                atan2(
                    (rightEye.y() - leftEye.y()).toDouble(),
                    (rightEye.x() - leftEye.x()).toDouble()
                )
            ).toFloat()
            val eyeDist = abs(rightEye.x() - leftEye.x())
            if (eyeDist > 0.01f) {
                yawRatio = ((nose.x() -
                    (leftEye.x() + rightEye.x()) / 2f) / eyeDist)
                    .coerceIn(-1.5f, 1.5f)
            }
        }
        val matrix = result.facialTransformationMatrixes()
            .orElse(null)?.firstOrNull()
        if (matrix != null && matrix.size == 16) {
            // Column-major: kolom Z wajah = (m[8], m[9], m[10]),
            // m[8] ~ sin(yaw); roll dari sumbu X wajah (m[0], m[1]).
            val matrixYaw = matrix[8].coerceIn(-1f, 1f)
            val matrixRoll = Math.toDegrees(
                atan2(matrix[1].toDouble(), matrix[0].toDouble())
            ).toFloat()
            if (abs(matrixRoll - rollDeg) <= 25f) {
                rollDeg = (rollDeg + matrixRoll) / 2f
            }
            // JANGAN pakai m[8] sebagai yaw: konvensinya membuat
            // wajah lurus terbaca menoleh penuh (hasil ditahan
            // terus di perangkat). Yaw landmark yang dipakai.
            AppState.cameraHeadY = yawRatio * 45f
        } else {
            AppState.cameraHeadY = yawRatio * 45f
        }
        AppState.cameraHeadZ = rollDeg

        maybeCalibrate(rawBlendshapes)
        val r = engine.update(
            ExpressionAnalysisEngine.Sample(
                nowMs = now, facePresent = true,
                blendshapes = blendshapes,
                headRollDeg = rollDeg, headYawRatio = yawRatio,
                blinkSuppressed = blinkSuppressed
            )
        )
        publish(r)
        // Template wajah pribadi (Pindai Wajah) bisa memicu ekspresi
        // apa pun yang difoto pengguna, termasuk manual/Speaking/
        // Blink. Syarat: kemiripan tinggi dan stabil 300 ms.
        val best = if (Settings.faceLockEnabled(context))
            engine.bestTemplate(blendshapes) else null
        if (best != null && best.second >= 0.55f) {
            if (templateCandidateName != best.first) {
                templateCandidateName = best.first
                templateCandidateSinceMs = now
            } else if (now - templateCandidateSinceMs >= 300L) {
                AppState.cameraExpressionName = best.first
                AppState.cameraConfidence =
                    maxOf(AppState.cameraConfidence, best.second)
            }
        } else {
            templateCandidateName = null
        }
        AppState.blendshapeText = KEY_BLENDSHAPES.joinToString("\n") {
            name -> "$name: ${percent(blendshapes[name] ?: 0f)}"
        }
        AppState.cameraStatus =
            "Kamera aktif: wajah terdeteksi (${landmarks.size} " +
                "landmark, ${"%.0f".format(AppState.cameraFps)} fps, " +
                "latency $latencyMs ms)" +
                if (!r.reliable) {
                    " — kepala terlalu menoleh, hasil ditahan" +
                        " (yaw ${"%.2f".format(yawRatio)}," +
                        " roll ${"%.0f".format(rollDeg)}°)"
                } else ""
    }

    private fun maybeCalibrate(blendshapes: Map<String, Float>) {
        if (!AppState.calibrationRequested) return
        if (!AppState.faceAcquired || !lastFrameQualityGood) {
            AppState.calibrationStatus =
                "Menunggu wajah stabil & cahaya cukup untuk kalibrasi…"
            return
        }
        for (name in ExpressionAnalysisEngine.CALIBRATION_BLENDSHAPES) {
            val v = blendshapes[name] ?: 0f
            calibrationSums[name] = (calibrationSums[name] ?: 0f) + v
            calibrationSumsSq[name] =
                (calibrationSumsSq[name] ?: 0f) + v * v
        }
        calibrationSamples++
        AppState.calibrationStatus =
            "Mengambil baseline wajah netral… " +
                "$calibrationSamples/$CALIBRATION_FRAMES frame"
        if (calibrationSamples >= CALIBRATION_FRAMES) {
            val averaged = calibrationSums.mapValues {
                it.value / calibrationSamples
            }
            Settings.saveBlendshapeBaseline(context, averaged)
            baseline = averaged
            var varianceSum = 0.0
            for ((name, sum) in calibrationSums) {
                val mean = sum / calibrationSamples
                val variance = (calibrationSumsSq[name] ?: 0f) /
                    calibrationSamples - mean * mean
                varianceSum += sqrt(variance.coerceAtLeast(0f).toDouble())
            }
            val meanStd = varianceSum / maxOf(1, calibrationSums.size)
            AppState.calibrationQuality = when {
                meanStd < 0.03 -> "Baik (stabil)"
                meanStd < 0.08 -> "Cukup"
                else -> "Kurang stabil — ulangi kalibrasi"
            }
            AppState.calibrationRequested = false
            calibrationSamples = 0
            calibrationSums.clear()
            calibrationSumsSq.clear()
            AppState.calibrationStatus =
                "Kalibrasi wajah netral tersimpan (baseline blendshape lokal)."
        }
    }

    private fun publish(r: ExpressionAnalysisEngine.Result) {
        AppState.cameraExpressionName = when (r.expression) {
            CameraCandidate.HAPPY -> Expression.HAPPY.name
            CameraCandidate.LAUGHING -> Expression.LAUGHING.name
            CameraCandidate.SURPRISED -> Expression.SURPRISED.name
            CameraCandidate.SHOCKED -> Expression.SHOCKED.name
            CameraCandidate.ANGRY -> Expression.ANGRY.name
            CameraCandidate.SAD -> Expression.SAD.name
            CameraCandidate.CONFUSED -> Expression.CONFUSED.name
            CameraCandidate.BLINK -> Expression.BLINK.name
            CameraCandidate.SLEEPY -> Expression.SLEEPY.name
            CameraCandidate.NONE -> null
        }
        AppState.cameraConfidence = r.confidence
        AppState.cameraStability = r.stability
        AppState.cameraCandidateName =
            if (r.candidate == CameraCandidate.NONE) null
            else r.candidate.name
        val order = listOf(
            CameraCandidate.HAPPY, CameraCandidate.LAUGHING,
            CameraCandidate.SURPRISED, CameraCandidate.SHOCKED,
            CameraCandidate.ANGRY, CameraCandidate.SAD,
            CameraCandidate.CONFUSED, CameraCandidate.SLEEPY,
            CameraCandidate.BLINK
        )
        AppState.expressionScoresText = order.joinToString("\n") { expr ->
            val score = r.scores[expr] ?: 0f
            val bars = (score * 10).toInt().coerceIn(0, 10)
            "${expr.name.padEnd(10)} ${"█".repeat(bars)}" +
                "${"░".repeat(10 - bars)} ${percent(score)}"
        } + "\nSTUNNED    (manual — indikator tidak cukup unik)"
    }

    private fun avg(bs: Map<String, Float>, a: String, b: String): Float =
        ((bs[a] ?: 0f) + (bs[b] ?: 0f)) / 2f

    private fun percent(v: Float): String = "${(v * 100).toInt()}%"

    companion object {
        private const val CALIBRATION_FRAMES = 30
        private val KEY_BLENDSHAPES = listOf(
            "mouthSmileLeft", "mouthSmileRight",
            "cheekSquintLeft", "cheekSquintRight",
            "eyeWideLeft", "eyeWideRight", "browInnerUp",
            "browDownLeft", "browDownRight", "jawOpen",
            "mouthFrownLeft", "mouthFrownRight",
            "mouthPressLeft", "mouthPressRight",
            "eyeBlinkLeft", "eyeBlinkRight",
            "eyeSquintLeft", "eyeSquintRight"
        )
    }
}

/**
 * OneEuro filter: smoothing adaptif — halus saat wajah diam
 * (jitter hilang), responsif saat gerakan cepat (ekspresi tidak
 * terasa telat). Parameter konservatif untuk blendshape 0..1.
 */
class OneEuroFilter(
    var minCutoffHz: Double = 1.2,
    var beta: Double = 0.02,
    private val derivativeCutoffHz: Double = 1.0
) {
    private var lastValue: Double? = null
    private var lastDerivative = 0.0
    private var lastTimeMs = 0L

    fun filter(value: Double, timeMs: Long): Double {
        val prev = lastValue
        if (prev == null || timeMs <= lastTimeMs) {
            lastValue = value
            lastTimeMs = timeMs
            lastDerivative = 0.0
            return value
        }
        val dtSec = (timeMs - lastTimeMs) / 1000.0
        lastTimeMs = timeMs
        val derivative = (value - prev) / dtSec
        val dAlpha = alpha(derivativeCutoffHz, dtSec)
        lastDerivative += dAlpha * (derivative - lastDerivative)
        val cutoff = minCutoffHz + beta * abs(lastDerivative)
        val a = alpha(cutoff, dtSec)
        val filtered = prev + a * (value - prev)
        lastValue = filtered
        return filtered
    }

    private fun alpha(cutoffHz: Double, dtSec: Double): Double {
        val tau = 1.0 / (2.0 * Math.PI * cutoffHz)
        return 1.0 / (1.0 + tau / dtSec)
    }
}
