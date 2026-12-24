package com.reactivesticker.live

import android.content.Context

/** Pengaturan pengguna yang disimpan antar sesi. */
object Settings {
    private const val PREFS = "reactive_sticker"
    const val DEFAULT_SIZE_DP = 140
    const val DEFAULT_SENSITIVITY = 55
    const val DEFAULT_HOLD_MS = 600
    const val DEFAULT_IDLE_OPACITY = 70
    const val DEFAULT_SPEAKING_OPACITY = 100
    const val DEFAULT_TRANSITION_IN_MS = 300
    const val DEFAULT_TRANSITION_OUT_MS = 700

    private fun prefs(c: Context) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sizeDp(c: Context): Int =
        prefs(c).getInt("size_dp", DEFAULT_SIZE_DP)

    fun sensitivity(c: Context): Int =
        prefs(c).getInt("sensitivity", DEFAULT_SENSITIVITY)

    fun holdMs(c: Context): Int =
        prefs(c).getInt("hold_ms", DEFAULT_HOLD_MS)

    /** Noise Rejection 0..100 (Voice 2.0, default 55). */
    fun noiseRejection(c: Context): Int =
        prefs(c).getInt("noise_rejection", 55).coerceIn(0, 100)

    /** Speech Hold minimum Speaking (ms, default 350). */
    fun speechHoldMs(c: Context): Int =
        prefs(c).getInt("speech_hold_ms", 350).coerceIn(0, 3000)

    fun voicePreset(c: Context): String =
        prefs(c).getString("voice_preset", "Normal") ?: "Normal"

    /** Noise floor hasil kalibrasi mikrofon; -90 = belum ada. */
    fun micCalibrationFloorDb(c: Context): Float =
        prefs(c).getFloat("mic_calibration_floor_db", -90f)

    fun agcEnabled(c: Context): Boolean =
        prefs(c).getBoolean("agc_enabled", true)

    /**
     * Opacity reaktif suara aktif/tidak. Kunci lama "fade_enabled"
     * (Tahap 4/5) dibaca sebagai nilai awal bila kunci baru belum ada.
     */
    fun reactiveOpacityEnabled(c: Context): Boolean {
        val p = prefs(c)
        return if (p.contains("reactive_enabled")) p.getBoolean("reactive_enabled", true)
        else p.getBoolean("fade_enabled", true)
    }

    /**
     * Opacity saat Idle (persen). Migrasi Tahap 5: nilai awal diambil
     * dari "min_opacity" lama bila kunci baru belum pernah disimpan.
     */
    fun idleOpacity(c: Context): Int {
        val p = prefs(c)
        val v = if (p.contains("idle_opacity")) p.getInt("idle_opacity", DEFAULT_IDLE_OPACITY)
        else p.getInt("min_opacity", DEFAULT_IDLE_OPACITY)
        return v.coerceIn(0, 100)
    }

    /**
     * Opacity saat Speaking (persen), apa adanya dari slider.
     * Migrasi Tahap 5: nilai awal dari "base_opacity" lama.
     * Untuk nilai yang benar-benar dipakai lihat [speakingOpacityEffective].
     */
    fun speakingOpacity(c: Context): Int {
        val p = prefs(c)
        val v = if (p.contains("speaking_opacity"))
            p.getInt("speaking_opacity", DEFAULT_SPEAKING_OPACITY)
        else p.getInt("base_opacity", DEFAULT_SPEAKING_OPACITY)
        return v.coerceIn(0, 100)
    }

    /**
     * Speaking Opacity yang dipakai animasi: tidak pernah lebih rendah
     * dari Idle Opacity, agar perilaku tidak terbalik. Nilai slider
     * pengguna sendiri tidak ditimpa.
     */
    fun speakingOpacityEffective(c: Context): Int =
        maxOf(idleOpacity(c), speakingOpacity(c))

    /** Durasi transisi naik Idle -> Speaking (ms). */
    fun transitionInMs(c: Context): Int =
        prefs(c).getInt("transition_in_ms", DEFAULT_TRANSITION_IN_MS)
            .coerceIn(0, 5000)

    /** Durasi transisi turun Speaking -> Idle (ms). */
    fun transitionOutMs(c: Context): Int =
        prefs(c).getInt("transition_out_ms", DEFAULT_TRANSITION_OUT_MS)
            .coerceIn(0, 10000)

    /**
     * Kurva fade opacity: "Eksponensial" (perilaku lama, default),
     * "Halus" (ease-in-out), "Linear", "Cepat di awal" (ease-out),
     * "Cepat di akhir" (ease-in).
     */
    fun fadeCurve(c: Context): String =
        prefs(c).getString("fade_curve", "Eksponensial") ?: "Eksponensial"

    /** Tahan di Speaking Opacity sebelum fade-out mulai (ms). */
    fun fadeOutDelayMs(c: Context): Int =
        prefs(c).getInt("fade_out_delay_ms", 0).coerceIn(0, 5000)

    /** Membesar saat Speaking (persen, 0 = tidak membesar). */
    fun speakingPulsePercent(c: Context): Int =
        prefs(c).getInt("speaking_pulse_percent", 8).coerceIn(0, 25)

    fun shakeEnabled(c: Context): Boolean =
        prefs(c).getBoolean("shake_enabled", true)
    fun shakeStyle(c: Context): String =
        prefs(c).getString("shake_style", "Goyang Napas")
            ?: "Goyang Napas"
    fun shakeStrength(c: Context): Int =
        prefs(c).getInt("shake_strength", 35).coerceIn(0, 100)
    fun jumpEnabled(c: Context): Boolean =
        prefs(c).getBoolean("jump_enabled", true)
    fun jumpStrength(c: Context): Int =
        prefs(c).getInt("jump_strength", 40).coerceIn(0, 100)
    fun micEnabled(c: Context): Boolean {
        // Migrasi sekali 2.6.7: paksa mic mati agar TikTok LIVE
        // dapat mikrofon; user menyalakan lagi manual bila mau.
        val p = prefs(c)
        if (!p.getBoolean("mic_off_migrated_267", false)) {
            p.edit().putBoolean("mic_enabled", false)
                .putBoolean("mic_off_migrated_267", true).apply()
            return false
        }
        return p.getBoolean("mic_enabled", false)
    }
    fun shareMicEnabled(c: Context): Boolean =
        prefs(c).getBoolean("share_mic_enabled", true)
    fun faceLockEnabled(c: Context): Boolean =
        prefs(c).getBoolean("face_lock_enabled", true)
    fun soundLockEnabled(c: Context): Boolean =
        prefs(c).getBoolean("sound_lock_enabled", true)
    fun idleRotationEnabled(c: Context): Boolean =
        prefs(c).getBoolean("idle_rotation_enabled", true)
    fun soundLockSensitivity(c: Context): Int =
        prefs(c).getInt("sound_lock_sensitivity", 50).coerceIn(0, 100)

    /** Target FPS analisis kamera 10..60 (default 30). */
    fun cameraTargetFps(c: Context): Int =
        prefs(c).getInt("camera_target_fps", 30).coerceIn(10, 60)

    /** Resolusi analisis kamera: 640x480 / 1280x720 / 1920x1080. */
    fun cameraResolution(c: Context): String =
        prefs(c).getString("camera_resolution", "1280x720") ?: "1280x720"

    /** Delegate kamera: "Otomatis" (GPU, fallback CPU) / "CPU saja". */
    fun cameraDelegateMode(c: Context): String =
        prefs(c).getString("camera_delegate_mode", "Otomatis") ?: "Otomatis"

    /** Kekuatan smoothing blendshape 0..100 (default 50). */
    fun cameraSmoothing(c: Context): Int =
        prefs(c).getInt("camera_smoothing", 50).coerceIn(0, 100)

    /** Auto Blink ekspresi saat Idle (Phase 1). */
    fun autoBlinkEnabled(c: Context): Boolean =
        prefs(c).getBoolean("auto_blink_enabled", true)

    /** Excited dipilih manual (Phase 1); Speaking tetap prioritas. */
    fun excitedManual(c: Context): Boolean =
        prefs(c).getBoolean("excited_manual", false)

    /**
     * Preferensi durasi Manual Override (detik): 5, 15, atau 0 =
     * Until Changed. Default 5.
     */
    fun manualDurationSec(c: Context): Int =
        prefs(c).getInt("manual_duration_sec", 5)

    /** Ekspresi manual terakhir (preferensi; aplikasi tetap mulai Auto). */
    fun lastManualExpression(c: Context): String? =
        prefs(c).getString("last_manual_expression", null)

    /** Camera Expression Detection aktif (opsional, default mati). */
    fun cameraEnabled(c: Context): Boolean =
        prefs(c).getBoolean("camera_enabled", false)

    /** Sensitivitas kamera 0..100 (default 55). */
    fun cameraSensitivity(c: Context): Int =
        prefs(c).getInt("camera_sensitivity", 55).coerceIn(0, 100)

    /** Expression Hold Duration kamera (ms, default 800). */
    fun expressionHoldMs(c: Context): Int =
        prefs(c).getInt("expression_hold_ms", 800).coerceIn(0, 5000)

    /** Panel Detection Debug ditampilkan (default mati). */
    fun debugEnabled(c: Context): Boolean =
        prefs(c).getBoolean("debug_enabled", false)


    /**
     * Baseline blendshape wajah netral (kalibrasi personal 2.0):
     * disimpan lokal sebagai "nama=nilai;..." — parameter angka,
     * bukan foto/video pengguna.
     */
    fun blendshapeBaseline(c: Context): Map<String, Float> {
        val raw = prefs(c).getString("blendshape_baseline", null)
            ?: return emptyMap()
        return raw.split(';').mapNotNull { part ->
            val kv = part.split('=')
            if (kv.size == 2) kv[0] to (kv[1].toFloatOrNull() ?: return@mapNotNull null)
            else null
        }.toMap()
    }

    fun saveBlendshapeBaseline(c: Context, baseline: Map<String, Float>) {
        val raw = baseline.entries.joinToString(";") {
            "${it.key}=${"%.4f".format(java.util.Locale.US, it.value)}"
        }
        prefs(c).edit().putString("blendshape_baseline", raw).apply()
    }

    fun clearBlendshapeBaseline(c: Context) {
        prefs(c).edit().remove("blendshape_baseline").apply()
    }

    /**
     * Template ekspresi pribadi hasil Pindai Wajah (Face ID):
     * rata-rata blendshape saat pengguna memfoto tiap ekspresi.
     * Yang disimpan hanya angka lokal, bukan foto wajah.
     * Format: EKSPRESI|nama=nilai;... dipisah baris.
     */
    fun faceTemplates(c: Context): Map<String, Map<String, Float>> {
        val raw = prefs(c).getString("face_templates", null)
            ?: return emptyMap()
        return raw.lines().mapNotNull { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val values = parts[1].split(';').mapNotNull { part ->
                val kv = part.split('=')
                if (kv.size == 2) {
                    kv[0] to (kv[1].toFloatOrNull()
                        ?: return@mapNotNull null)
                } else null
            }.toMap()
            if (values.isEmpty()) null else parts[0] to values
        }.toMap()
    }

    fun saveFaceTemplate(
        c: Context, expression: String, values: Map<String, Float>
    ) {
        val all = faceTemplates(c).toMutableMap()
        all[expression] = values
        val raw = all.entries.joinToString("\n") { (expr, map) ->
            expr + "|" + map.entries.joinToString(";") {
                "${it.key}=${"%.4f".format(java.util.Locale.US, it.value)}"
            }
        }
        prefs(c).edit().putString("face_templates", raw).apply()
    }

    /**
     * Migrasi Expression Quality Upgrade: fitur Glow dihapus
     * sepenuhnya. Kunci pengaturan Glow lama dibuang dengan aman;
     * data avatar/PNG dan pengaturan lain tidak disentuh.
     */
    fun migrateRemoveGlow(c: Context) {
        val p = prefs(c)
        if (p.contains("glow_enabled") || p.contains("glow_intensity")) {
            p.edit().remove("glow_enabled").remove("glow_intensity").apply()
        }
    }

    fun posX(c: Context): Int =
        prefs(c).getInt("pos_x", -1)

    fun posY(c: Context): Int =
        prefs(c).getInt("pos_y", -1)

    fun save(
        c: Context, sizeDp: Int? = null, sensitivity: Int? = null, holdMs: Int? = null,
        reactiveOpacityEnabled: Boolean? = null,
        idleOpacity: Int? = null, speakingOpacity: Int? = null,
        transitionInMs: Int? = null, transitionOutMs: Int? = null,
        autoBlinkEnabled: Boolean? = null, excitedManual: Boolean? = null,
        manualDurationSec: Int? = null, lastManualExpression: String? = null,
        cameraEnabled: Boolean? = null, cameraSensitivity: Int? = null,
        expressionHoldMs: Int? = null, debugEnabled: Boolean? = null,
        noiseRejection: Int? = null, speechHoldMs: Int? = null,
        voicePreset: String? = null, micCalibrationFloorDb: Float? = null,
        agcEnabled: Boolean? = null,
        fadeCurve: String? = null, fadeOutDelayMs: Int? = null,
        speakingPulsePercent: Int? = null,
        cameraTargetFps: Int? = null, cameraResolution: String? = null,
        cameraDelegateMode: String? = null, cameraSmoothing: Int? = null,
        shakeEnabled: Boolean? = null, shakeStyle: String? = null,
        shakeStrength: Int? = null, jumpEnabled: Boolean? = null,
        jumpStrength: Int? = null, soundLockSensitivity: Int? = null,
        faceLockEnabled: Boolean? = null,
        shareMicEnabled: Boolean? = null,
        micEnabled: Boolean? = null,
        soundLockEnabled: Boolean? = null,
        idleRotationEnabled: Boolean? = null
    ) {
        val e = prefs(c).edit()
        sizeDp?.let { e.putInt("size_dp", it) }
        sensitivity?.let { e.putInt("sensitivity", it) }
        holdMs?.let { e.putInt("hold_ms", it) }
        reactiveOpacityEnabled?.let { e.putBoolean("reactive_enabled", it) }
        idleOpacity?.let { e.putInt("idle_opacity", it.coerceIn(0, 100)) }
        speakingOpacity?.let { e.putInt("speaking_opacity", it.coerceIn(0, 100)) }
        transitionInMs?.let { e.putInt("transition_in_ms", it.coerceIn(0, 5000)) }
        transitionOutMs?.let { e.putInt("transition_out_ms", it.coerceIn(0, 10000)) }
        fadeCurve?.let { e.putString("fade_curve", it) }
        fadeOutDelayMs?.let {
            e.putInt("fade_out_delay_ms", it.coerceIn(0, 5000))
        }
        speakingPulsePercent?.let {
            e.putInt("speaking_pulse_percent", it.coerceIn(0, 25))
        }
        cameraTargetFps?.let {
            e.putInt("camera_target_fps", it.coerceIn(10, 60))
        }
        cameraResolution?.let { e.putString("camera_resolution", it) }
        cameraDelegateMode?.let { e.putString("camera_delegate_mode", it) }
        cameraSmoothing?.let {
            e.putInt("camera_smoothing", it.coerceIn(0, 100))
        }
        shakeEnabled?.let { e.putBoolean("shake_enabled", it) }
        shakeStyle?.let { e.putString("shake_style", it) }
        shakeStrength?.let {
            e.putInt("shake_strength", it.coerceIn(0, 100))
        }
        jumpEnabled?.let { e.putBoolean("jump_enabled", it) }
        jumpStrength?.let {
            e.putInt("jump_strength", it.coerceIn(0, 100))
        }
        soundLockSensitivity?.let {
            e.putInt("sound_lock_sensitivity", it.coerceIn(0, 100))
        }
        micEnabled?.let { e.putBoolean("mic_enabled", it) }
        shareMicEnabled?.let { e.putBoolean("share_mic_enabled", it) }
        faceLockEnabled?.let { e.putBoolean("face_lock_enabled", it) }
        soundLockEnabled?.let {
            e.putBoolean("sound_lock_enabled", it)
        }
        idleRotationEnabled?.let {
            e.putBoolean("idle_rotation_enabled", it)
        }
        autoBlinkEnabled?.let { e.putBoolean("auto_blink_enabled", it) }
        excitedManual?.let { e.putBoolean("excited_manual", it) }
        manualDurationSec?.let { e.putInt("manual_duration_sec", it) }
        lastManualExpression?.let { e.putString("last_manual_expression", it) }
        cameraEnabled?.let { e.putBoolean("camera_enabled", it) }
        cameraSensitivity?.let { e.putInt("camera_sensitivity", it.coerceIn(0, 100)) }
        expressionHoldMs?.let { e.putInt("expression_hold_ms", it.coerceIn(0, 5000)) }
        debugEnabled?.let { e.putBoolean("debug_enabled", it) }
        noiseRejection?.let { e.putInt("noise_rejection", it.coerceIn(0, 100)) }
        speechHoldMs?.let { e.putInt("speech_hold_ms", it.coerceIn(0, 3000)) }
        voicePreset?.let { e.putString("voice_preset", it) }
        micCalibrationFloorDb?.let { e.putFloat("mic_calibration_floor_db", it) }
        agcEnabled?.let { e.putBoolean("agc_enabled", it) }
        e.apply()
    }

    fun savePosition(c: Context, x: Int, y: Int) {
        prefs(c).edit()
            .putInt("pos_x", x).putInt("pos_y", y).apply()
    }
}

/** Keadaan bersama antara service dan layar utama (satu proses). */
object AppState {
    @Volatile var running = false
    @Volatile var liveMode = false
    @Volatile var intensity = 0f
    @Volatile var speaking = false
    /** Preview fade dari Settings: paksa Speaking sampai waktu ini. */
    @Volatile var opacityPreviewUntilMs: Long = 0L
    @Volatile var levelDb = -90f
    @Volatile var voiceRatio = 0f
    @Volatile var audioStatus = "Mikrofon belum berjalan"

    /**
     * Manual Expression Override aktif (Hybrid). Hanya di memori:
     * aplikasi/proses dimulai ulang selalu kembali ke Auto Mode.
     * manualUntilElapsedMs memakai SystemClock.elapsedRealtime;
     * Long.MAX_VALUE berarti Until Changed.
     */
    @Volatile var manualExpressionName: String? = null
    @Volatile var manualUntilElapsedMs: Long = 0L

    /** Hasil Camera Expression Detection terbaru (nama Expression/null). */
    @Volatile var cameraExpressionName: String? = null
    @Volatile var soundExpressionName: String? = null
    @Volatile var soundUntilElapsedMs: Long = 0L
    @Volatile var soundLockStatus: String = ""
    @Volatile var cameraStatus: String = "Kamera mati"
    @Volatile var cameraFacePresent: Boolean = false
    @Volatile var cameraSmileProb: Float = -1f
    @Volatile var cameraEyeOpenProb: Float = -1f

    /** Data Detection Debug (diisi CameraExpressionDetector/StickerView). */
    @Volatile var cameraConfidence: Float = 0f
    @Volatile var cameraStability: Float = 0f
    @Volatile var cameraCandidateName: String? = null
    @Volatile var cameraHeadY: Float = 0f
    @Volatile var cameraHeadZ: Float = 0f
    @Volatile var cameraTrackingId: Int = -1
    @Volatile var activeExpressionName: String = "IDLE"
    @Volatile var activeDetectionSource: String = "Idle"

    /** Expression Test Mode 2.0 (MediaPipe blendshape). */
    @Volatile var cameraLatencyMs: Long = -1L
    @Volatile var cameraLandmarkCount: Int = 0
    @Volatile var blendshapeText: String = ""
    @Volatile var expressionScoresText: String = ""
    @Volatile var calibrationRequested: Boolean = false
    @Volatile var calibrationStatus: String = ""

    /** Audio Debug Panel (Voice Detection 2.0). */
    @Volatile var noiseFloorDb: Float = -65f
    @Volatile var speechConfidence: Float = 0f
    @Volatile var vadState: String = "Idle"
    @Volatile var voiceLatencyMs: Float = 0f
    @Volatile var activeAudioEffects: String = "-"
    @Volatile var voiceReason: String = ""
    @Volatile var zeroCrossingRate: Float = 0f
    @Volatile var spectralFlux: Float = 0f
    @Volatile var micCalibrationRequested: Boolean = false
    @Volatile var micCalibrationStatus: String = ""

    /** Stabilisasi: jejak state untuk debug & status yang jujur. */
    @Volatile var lastSpeechAtMs: Long = 0L
    @Volatile var releaseInMs: Long = 0L
    @Volatile var lastStateChangeMs: Long = 0L
    @Volatile var detectionError: String = ""
    @Volatile var cameraFramesProcessed: Long = 0L
    @Volatile var cameraLastFrameAtMs: Long = 0L
    @Volatile var cameraInputResolution: String = "-"
    @Volatile var cameraDelegate: String = "-"
    @Volatile var cameraLastFaceAtMs: Long = 0L
    @Volatile var cameraFrameQuality: String = "-"
    @Volatile var cameraProblemSource: String = "-"
    @Volatile var faceAcquisitionState: String = "Camera Initializing"
    @Volatile var cameraOpenState: String = "Closed"
    @Volatile var cameraFps: Float = 0f
    @Volatile var faceLostCount: Int = 0
    @Volatile var faceAcquired: Boolean = false
    @Volatile var blendshapeCount: Int = 0
    @Volatile var calibrationQuality: String = "-"
    @Volatile var modelError: String = ""

    /** Bersihkan seluruh state deteksi (service berhenti/mati). */
    fun resetDetection() {
        speaking = false
        intensity = 0f
        vadState = "Idle"
        speechConfidence = 0f
        releaseInMs = 0L
        cameraExpressionName = null
        cameraCandidateName = null
        cameraFacePresent = false
        cameraConfidence = 0f
        cameraStability = 0f
        activeExpressionName = Expression.IDLE.name
        activeDetectionSource = "Idle"
        manualExpressionName = null
        manualUntilElapsedMs = 0L
    }
}
