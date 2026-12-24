package com.reactivesticker.live

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Foreground service yang memegang overlay sticker + deteksi suara.
 *
 * Setup Mode: sticker bisa digeser dengan jari.
 * LIVE Mode: posisi/ukuran terkunci dan jendela overlay dibuat
 * FLAG_NOT_TOUCHABLE, sehingga sentuhan diteruskan ke aplikasi di
 * bawahnya dan sticker tidak bisa tergeser tidak sengaja.
 *
 * Service ini yang membuat LIVE Mode tetap berjalan saat pengguna
 * berpindah ke TikTok.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_SETUP = "com.reactivesticker.live.SETUP"
        const val ACTION_LIVE = "com.reactivesticker.live.LIVE"
        const val ACTION_STOP = "com.reactivesticker.live.STOP"
        const val ACTION_UPDATE = "com.reactivesticker.live.UPDATE"
        private const val CHANNEL_ID = "reactive_sticker_live"
        private const val NOTIF_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private var stickerView: StickerView? = null
    private var params: WindowManager.LayoutParams? = null
    private val detector by lazy { VoiceDetector(this) }
    private val cameraDetector by lazy { CameraExpressionDetector(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var liveMode = false

    // Cache bitmap ekspresi: didekode ulang hanya bila file berubah,
    // bukan setiap frame dan bukan setiap update pengaturan.
    private val bitmapCache = HashMap<String, Pair<Long, android.graphics.Bitmap?>>()

    private val intensityTicker = object : Runnable {
        override fun run() {
            stickerView?.intensityTarget = AppState.intensity
            stickerView?.speakingTarget = AppState.speaking ||
                android.os.SystemClock.elapsedRealtime() <
                AppState.opacityPreviewUntilMs
            stickerView?.postInvalidateOnAnimation()
            handler.postDelayed(this, 50)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Settings.migrateRemoveGlow(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                applySettings()
                return START_NOT_STICKY
            }
            ACTION_LIVE -> liveMode = true
            ACTION_SETUP -> liveMode = false
            else -> { /* mulai ulang tanpa aksi: pertahankan mode */ }
        }

        if (!hasMicPermission() || !AndroidSettings.canDrawOverlays(this)) {
            AppState.audioStatus =
                "Izin mikrofon/overlay belum lengkap, service tidak dimulai"
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundWithType()
        AppState.running = true
        AppState.liveMode = liveMode
        showOrUpdateOverlay()
        syncVoiceSettings()
        if (Settings.micEnabled(this)) detector.start()
        else AppState.audioStatus =
            "Mikrofon dilepas untuk TikTok LIVE"
        syncCamera()
        handler.removeCallbacks(intensityTicker)
        handler.post(intensityTicker)
        updateNotification()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(intensityTicker)
        detector.stop()
        cameraDetector.stop()
        removeOverlay()
        AppState.running = false
        AppState.liveMode = false
        AppState.resetDetection()
        AppState.cameraStatus = "Kamera mati"
        super.onDestroy()
    }

    private fun stopEverything() {
        handler.removeCallbacks(intensityTicker)
        detector.stop()
        cameraDetector.stop()
        removeOverlay()
        AppState.running = false
        AppState.liveMode = false
        AppState.resetDetection()
        AppState.cameraStatus = "Kamera mati"
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun cameraWanted(): Boolean =
        Settings.cameraEnabled(this) && hasCameraPermission()

    /**
     * Mulai/hentikan kamera mengikuti pengaturan. Kamera opsional:
     * gagal/tidak tersedia tidak pernah menghentikan overlay, voice,
     * atau manual. Tipe FGS camera hanya dipakai bila pengguna
     * mengaktifkan kamera dan izin diberikan.
     */
    private var appliedCameraConfig = ""

    private fun syncCamera() {
        if (cameraWanted()) {
            cameraDetector.sensitivity = Settings.cameraSensitivity(this)
            cameraDetector.holdMs = Settings.expressionHoldMs(this)
            cameraDetector.baseline = Settings.blendshapeBaseline(this)
            cameraDetector.templates = Settings.faceTemplates(this)
            cameraDetector.targetFps = Settings.cameraTargetFps(this)
            cameraDetector.smoothingStrength =
                Settings.cameraSmoothing(this)
            // Resolusi/delegate hanya bisa berubah dengan restart
            // sesi kamera; FPS/smoothing berlaku langsung.
            val config = Settings.cameraResolution(this) + "|" +
                Settings.cameraDelegateMode(this)
            if (cameraDetector.isRunning() &&
                appliedCameraConfig.isNotEmpty() &&
                appliedCameraConfig != config
            ) {
                cameraDetector.stop()
            }
            cameraDetector.resolution = Settings.cameraResolution(this)
            cameraDetector.delegateMode =
                Settings.cameraDelegateMode(this)
            appliedCameraConfig = config
            if (!cameraDetector.isRunning()) {
                // Naikkan tipe FGS sebelum membuka kamera (Android 14+).
                try {
                    startForegroundWithType()
                } catch (_: Exception) {
                }
                cameraDetector.start()
            }
        } else {
            if (cameraDetector.isRunning()) cameraDetector.stop()
            AppState.cameraExpressionName = null
            AppState.cameraStatus = when {
                !Settings.cameraEnabled(this) -> "Kamera mati"
                !hasCameraPermission() -> "Izin kamera belum diberikan"
                else -> "Kamera mati"
            }
        }
    }

    private fun startForegroundWithType() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = 0
            if (Settings.micEnabled(this)) {
                type = type or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (cameraWanted()) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (type == 0) {
                type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                startForeground(NOTIF_ID, notification, type)
            } catch (e: Exception) {
                // Mis. dimulai dari background tanpa hak tipe camera:
                // turun ke microphone saja, overlay tetap jalan.
                startForeground(
                    NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                if (cameraWanted()) {
                    AppState.cameraStatus =
                        "Kamera tidak dapat dimulai dari background; " +
                            "buka Voxora lalu mulai lagi. Voice/Manual tetap jalan."
                }
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun syncVoiceSettings() {
        detector.sensitivity = Settings.sensitivity(this)
        detector.holdMs = Settings.holdMs(this)
        detector.noiseRejection = Settings.noiseRejection(this)
        detector.speechHoldMs = Settings.speechHoldMs(this)
        detector.agcEnabled = Settings.agcEnabled(this)
        detector.calibrationFloorDb = Settings.micCalibrationFloorDb(this)
    }

    private fun applySettings() {
        syncVoiceSettings()
        if (AppState.running) {
            if (Settings.micEnabled(this)) detector.start()
            else {
                detector.stop()
                AppState.audioStatus =
                    "Mikrofon dilepas untuk TikTok LIVE"
            }
        }
        if (AppState.running) syncCamera()
        if (stickerView != null) showOrUpdateOverlay()
    }

    private fun windowSizePx(): Int {
        val density = resources.displayMetrics.density
        // Geometri jendela dipertahankan agar ukuran avatar tidak berubah.
        return (Settings.sizeDp(this) * 1.5f * density).roundToInt()
    }

    private fun showOrUpdateOverlay() {
        val size = windowSizePx()
        val metrics = resources.displayMetrics
        val existing = params
        val p = existing ?: WindowManager.LayoutParams(
            size, size,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val savedX = Settings.posX(this@OverlayService)
            val savedY = Settings.posY(this@OverlayService)
            x = if (savedX >= 0) savedX else (metrics.widthPixels - size) / 2
            y = if (savedY >= 0) savedY else (metrics.heightPixels * 0.35f).roundToInt()
        }
        p.width = size
        p.height = size
        p.x = p.x.coerceIn(0, maxOf(0, metrics.widthPixels - size))
        p.y = p.y.coerceIn(0, maxOf(0, metrics.heightPixels - size))
        p.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            if (liveMode) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0
        params = p

        val view = stickerView ?: StickerView(this).also { v ->
            stickerView = v
            v.setOnTouchListener { _, event -> onStickerTouch(event) }
            windowManager.addView(v, p)
        }
        if (existing != null) {
            try { windowManager.updateViewLayout(view, p) } catch (_: Exception) {}
        }
        view.expressionBitmaps = Expression.entries.mapNotNull { expr ->
            cachedBitmap(ExpressionStore.file(this, expr).absolutePath) {
                ExpressionStore.loadBitmap(this, expr)
            }?.let { expr to it }
        }.toMap()
        view.legacyBitmap = cachedBitmap(
            java.io.File(filesDir, "sticker.png").absolutePath
        ) { StickerStore.loadBitmap(this) }
        view.autoBlinkEnabled = Settings.autoBlinkEnabled(this)
        view.reactiveOpacityEnabled = Settings.reactiveOpacityEnabled(this)
        view.idleOpacityPercent = Settings.idleOpacity(this)
        view.speakingOpacityPercent = Settings.speakingOpacity(this)
        view.transitionInMs = Settings.transitionInMs(this)
        view.transitionOutMs = Settings.transitionOutMs(this)
        view.fadeCurve = Settings.fadeCurve(this)
        view.fadeOutDelayMs = Settings.fadeOutDelayMs(this)
        view.speakingPulsePercent = Settings.speakingPulsePercent(this)
        view.shakeEnabled = Settings.shakeEnabled(this)
        view.shakeStyle = Settings.shakeStyle(this)
        view.shakeStrength = Settings.shakeStrength(this)
        view.jumpEnabled = Settings.jumpEnabled(this)
        view.jumpStrength = Settings.jumpStrength(this)
        view.idleRotationEnabled = Settings.idleRotationEnabled(this)
        view.speakingTarget = AppState.speaking
        view.intensityTarget = AppState.intensity
        view.postInvalidateOnAnimation()
    }

    private fun cachedBitmap(
        path: String, load: () -> android.graphics.Bitmap?
    ): android.graphics.Bitmap? {
        val f = java.io.File(path)
        val stamp = if (f.exists()) f.lastModified() * 31 + f.length() else -1L
        val hit = bitmapCache[path]
        if (hit != null && hit.first == stamp) return hit.second
        val bmp = if (stamp >= 0L) load() else null
        bitmapCache[path] = stamp to bmp
        return bmp
    }

    private var dragStartX = 0
    private var dragStartY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f

    private fun onStickerTouch(event: MotionEvent): Boolean {
        if (liveMode) return false // LIVE terkunci; sentuhan tembus via flag
        val p = params ?: return false
        val view = stickerView ?: return false
        val metrics = resources.displayMetrics
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = p.x
                dragStartY = p.y
                touchStartX = event.rawX
                touchStartY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                p.x = (dragStartX + (event.rawX - touchStartX)).roundToInt()
                    .coerceIn(0, maxOf(0, metrics.widthPixels - p.width))
                p.y = (dragStartY + (event.rawY - touchStartY)).roundToInt()
                    .coerceIn(0, maxOf(0, metrics.heightPixels - p.height))
                try { windowManager.updateViewLayout(view, p) } catch (_: Exception) {}
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                Settings.savePosition(this, p.x, p.y)
                return true
            }
        }
        return false
    }

    private fun removeOverlay() {
        stickerView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        stickerView = null
        params = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Voxora",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Overlay avatar dan deteksi suara saat LIVE"
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun servicePendingIntent(action: String, code: Int): PendingIntent {
        val intent = Intent(this, OverlayService::class.java).setAction(action)
        return PendingIntent.getService(
            this, code, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.presence_audio_online)
            .setContentTitle("Voxora")
            .setContentText(
                if (liveMode) "LIVE Mode: sticker terkunci, sentuhan tembus"
                else "Setup Mode: geser sticker ke posisi yang diinginkan"
            )
            .setContentIntent(openApp)
            .setOngoing(true)
            .apply {
                if (!liveMode) {
                    addAction(
                        android.R.drawable.ic_lock_lock, "Kunci (LIVE Mode)",
                        servicePendingIntent(ACTION_LIVE, 1)
                    )
                }
                addAction(
                    android.R.drawable.ic_menu_close_clear_cancel, "Berhenti",
                    servicePendingIntent(ACTION_STOP, 2)
                )
            }
            .build()
    }

    private fun updateNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification())
    }
}
