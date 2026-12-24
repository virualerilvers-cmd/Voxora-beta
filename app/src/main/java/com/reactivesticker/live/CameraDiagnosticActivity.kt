package com.reactivesticker.live

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MediaImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker

/**
 * Prototype diagnosis terisolasi (tahap 1 investigasi):
 * kamera + kondisi sama, dua jalur input, CPU-only.
 * A = YUV_420_888 -> MediaImageBuilder (pipeline utama sekarang).
 * B = YUV -> Bitmap ARGB_8888 (buffer dipakai ulang) ->
 *     BitmapImageBuilder (jalur contoh resmi MediaPipe).
 * Tidak menyentuh CameraExpressionDetector/OverlayService/engine.
 */
class CameraDiagnosticActivity : Activity() {

    private lateinit var stats: TextView
    private lateinit var preview: TextureView
    @Volatile private var pathB = false
    @Volatile private var rotationDegrees = 0
    @Volatile private var analyzing = false
    @Volatile private var analyzingSinceMs = 0L
    @Volatile private var running = false
    private var lastAnalyzeMs = 0L
    private var frameCount = 0L
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0
    private var fps = 0f
    private var latencyMs = -1L
    private var faceDetected = false
    private var landmarkCount = 0
    private var cameraStatus = "Memulai…"
    private var modelError = "-"
    private var resolution = "-"

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var landmarker: FaceLandmarker? = null
    private var bitmap: Bitmap? = null
    private var pixels: IntArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        preview = TextureView(this)
        root.addView(
            preview,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 900
            )
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row.addView(Button(this).apply {
            text = "Jalur A: YUV"
            setOnClickListener { pathB = false; modelError = "-"; render() }
        })
        row.addView(Button(this).apply {
            text = "Jalur B: Bitmap"
            setOnClickListener { pathB = true; modelError = "-"; render() }
        })
        row.addView(Button(this).apply {
            text = "Rotasi +90°"
            setOnClickListener {
                rotationDegrees = (rotationDegrees + 90) % 360
                render()
            }
        })
        root.addView(row)
        stats = TextView(this).apply { textSize = 15f }
        root.addView(stats)
        setContentView(ScrollView(this).apply { addView(root) })
        render()
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
        }
        preview.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture, w: Int, h: Int
                ) = startCamera()
                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture, w: Int, h: Int
                ) {}
                override fun onSurfaceTextureDestroyed(
                    surface: SurfaceTexture
                ): Boolean { stopCamera(); return true }
                override fun onSurfaceTextureUpdated(
                    surface: SurfaceTexture
                ) {}
            }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults
        )
        if (preview.isAvailable) startCamera()
    }

    private fun render() {
        runOnUiThread {
            stats.text =
                "Active Input Path: " +
                    (if (pathB) "B (Bitmap ARGB_8888)" else
                        "A (YUV MediaImageBuilder)") + "\n" +
                    "Delegate: CPU (paksa)\n" +
                    "Camera Status: $cameraStatus\n" +
                    "Frame Count: $frameCount\n" +
                    "FPS: ${"%.1f".format(fps)}\n" +
                    "Input Resolution: $resolution\n" +
                    "Rotation: $rotationDegrees°\n" +
                    "Processing Latency: " +
                        (if (latencyMs < 0) "-" else "$latencyMs ms") + "\n" +
                    "Face Detected: " +
                        (if (faceDetected) "YA" else "tidak") + "\n" +
                    "Landmark Count: $landmarkCount\n" +
                    "Exact Model Error: $modelError"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera() {
        if (running) return
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraStatus = "Izin kamera belum diberikan"
            render()
            return
        }
        running = true
        val t = HandlerThread("voxora-diagnostic").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        try {
            landmarker = FaceLandmarker.createFromOptions(
                this,
                FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder()
                            .setModelAssetPath("face_landmarker.task")
                            .setDelegate(Delegate.CPU)
                            .build()
                    )
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setNumFaces(1)
                    .setOutputFaceBlendshapes(true)
                    .setMinFaceDetectionConfidence(0.5f)
                    .setMinFacePresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .setResultListener { result, input ->
                        try { input?.close() } catch (_: Exception) {}
                        analyzing = false
                        frameCount++
                        val now = SystemClock.elapsedRealtime()
                        latencyMs = (now - result.timestampMs())
                            .coerceAtLeast(0)
                        if (fpsWindowStart == 0L) fpsWindowStart = now
                        fpsWindowFrames++
                        if (now - fpsWindowStart >= 1000L) {
                            fps = fpsWindowFrames * 1000f /
                                (now - fpsWindowStart)
                            fpsWindowStart = now
                            fpsWindowFrames = 0
                        }
                        val lm = result.faceLandmarks().firstOrNull()
                        faceDetected = lm != null
                        landmarkCount = lm?.size ?: 0
                        render()
                    }
                    .setErrorListener { error ->
                        analyzing = false
                        modelError = error.toString()
                        render()
                    }
                    .build()
            )
        } catch (e: Exception) {
            cameraStatus = "Model gagal dibuat"
            modelError = e.toString()
            render()
            return
        }
        try {
            val manager =
                getSystemService(CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            } ?: manager.cameraIdList.firstOrNull()
            if (cameraId == null) {
                cameraStatus = "Kamera tidak tersedia"
                render()
                return
            }
            val chars = manager.getCameraCharacteristics(cameraId)
            val sensor = chars.get(
                CameraCharacteristics.SENSOR_ORIENTATION
            ) ?: 0
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay.rotation * 90
            rotationDegrees = (sensor + display) % 360
            val sizes = chars.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            )?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val chosen = sizes.minByOrNull {
                kotlin.math.abs(it.width - 640) +
                    kotlin.math.abs(it.height - 480)
            }
            val w = chosen?.width ?: 640
            val hgt = chosen?.height ?: 480
            resolution = "${w}x$hgt YUV_420_888"
            val r = ImageReader.newInstance(
                w, hgt, ImageFormat.YUV_420_888, 3
            )
            reader = r
            r.setOnImageAvailableListener({ onFrame(it) }, h)
            val texture = preview.surfaceTexture ?: return
            texture.setDefaultBufferSize(w, hgt)
            val previewSurface = Surface(texture)
            manager.openCamera(cameraId, object :
                CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(
                        listOf(previewSurface, r.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(
                                s: CameraCaptureSession
                            ) {
                                session = s
                                val req = device.createCaptureRequest(
                                    CameraDevice.TEMPLATE_PREVIEW
                                ).apply {
                                    addTarget(previewSurface)
                                    addTarget(r.surface)
                                }
                                s.setRepeatingRequest(req.build(), null, h)
                                cameraStatus = "Kamera terbuka, streaming"
                                render()
                            }
                            override fun onConfigureFailed(
                                s: CameraCaptureSession
                            ) {
                                cameraStatus = "Session gagal dikonfigurasi"
                                render()
                            }
                        }, h
                    )
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraStatus = "Kamera terputus"
                    render()
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraStatus = "Camera error code $error"
                    render()
                }
            }, h)
        } catch (e: Exception) {
            cameraStatus = "Gagal membuka kamera"
            modelError = e.toString()
            render()
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        val now = SystemClock.elapsedRealtime()
        if (analyzing && now - analyzingSinceMs > 1500L) {
            analyzing = false
            modelError = "Timeout frame >1,5 detik"
        }
        if (!running || analyzing || now - lastAnalyzeMs < 100L) {
            image.close()
            return
        }
        val marker = landmarker
        if (marker == null) {
            image.close()
            return
        }
        lastAnalyzeMs = now
        analyzing = true
        analyzingSinceMs = now
        val processing = ImageProcessingOptions.builder()
            .setRotationDegrees(rotationDegrees)
            .build()
        try {
            if (pathB) {
                val bmp = yuvToBitmap(image)
                image.close()
                marker.detectAsync(
                    BitmapImageBuilder(bmp).build(), processing, now
                )
            } else {
                // Kepemilikan image berpindah ke MPImage; ditutup di
                // result listener. Exception -> ditutup di catch.
                marker.detectAsync(
                    MediaImageBuilder(image).build(), processing, now
                )
            }
        } catch (e: Exception) {
            analyzing = false
            try { image.close() } catch (_: Exception) {}
            modelError = e.toString()
            render()
        }
    }

    /** YUV_420_888 -> Bitmap ARGB_8888, buffer dipakai ulang. */
    private fun yuvToBitmap(image: Image): Bitmap {
        val w = image.width
        val h = image.height
        var bmp = bitmap
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            pixels = IntArray(w * h)
        }
        val px = pixels!!
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        for (row in 0 until h) {
            val yRow = row * yPlane.rowStride
            val uvRow = (row / 2) * uPlane.rowStride
            val uvRowV = (row / 2) * vPlane.rowStride
            for (col in 0 until w) {
                val yv = (yBuf.get(yRow + col * yPlane.pixelStride)
                    .toInt() and 0xFF) - 16
                val uvCol = col / 2
                val uv = (uBuf.get(
                    uvRow + uvCol * uPlane.pixelStride
                ).toInt() and 0xFF) - 128
                val vv = (vBuf.get(
                    uvRowV + uvCol * vPlane.pixelStride
                ).toInt() and 0xFF) - 128
                val y1192 = 1192 * yv
                var r = y1192 + 1634 * vv
                var g = y1192 - 833 * vv - 400 * uv
                var b = y1192 + 2066 * uv
                r = r.coerceIn(0, 262143) shr 10
                g = g.coerceIn(0, 262143) shr 10
                b = b.coerceIn(0, 262143) shr 10
                px[row * w + col] =
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun stopCamera() {
        running = false
        analyzing = false
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { landmarker?.close() } catch (_: Exception) {}
        session = null
        camera = null
        reader = null
        landmarker = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    override fun onDestroy() {
        stopCamera()
        super.onDestroy()
    }
}
