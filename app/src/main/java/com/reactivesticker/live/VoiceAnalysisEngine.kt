package com.reactivesticker.live

import kotlin.math.abs

/**
 * VoiceAnalysisEngine: VAD lokal berbasis kombinasi fitur audio,
 * murni tanpa Android agar bisa diuji simulasi. Bukan WebRTC VAD
 * (tidak ada library VAD resmi Android yang ringan untuk ini);
 * pendekatannya menggabungkan:
 *
 * - Adaptive noise floor: belajar hanya saat tidak bicara dan
 *   confidence rendah; naik sangat lambat, turun lebih cepat;
 *   baseline TIDAK mengikuti suara bicara aktif.
 * - SNR terhadap noise floor (bukan threshold volume statis).
 * - Rasio energi pita suara 300-3400 Hz (salah satu indikator,
 *   bukan bukti pasti suara manusia).
 * - Zero Crossing Rate (suara manusia di tengah; hiss/noise
 *   sangat tinggi, dengung/bass sangat rendah).
 * - Harmonicity (autokorelasi ternormalisasi): suara manusia
 *   bergetar periodik; banyak noise/game tidak.
 * - Spectral flux: onset bicara berubah cepat; musik/bising
 *   konstan berubah lambat.
 * - Penalti bass-heavy (energi <300 Hz dominan: musik/game).
 *
 * Voice State Manager: minimum speech duration (kandidat harus
 * konsisten, kecuali onset sangat kuat), hysteresis confidence,
 * speech hold minimum, release delay yang bisa diatur, dan
 * cooldown kandidat lemah setelah release agar tidak berkedip.
 * Semua durasi dari timestamp aktual frame.
 */
class VoiceAnalysisEngine(
    var sensitivity: Int = 55,
    /** 0..100: makin tinggi makin ketat menolak musik/noise. */
    var noiseRejection: Int = 55,
    /** Durasi minimum Speaking dipertahankan (ms). */
    var speechHoldMs: Int = 350,
    /** Jeda setelah suara hilang sebelum kembali Idle (ms). */
    var releaseDelayMs: Int = 600,
    /** Offset kalibrasi mikrofon (dB) dari kalibrasi pengguna. */
    var calibrationDb: Float = 0f,
    /** Noise floor awal dari kalibrasi; -90 = belum ada. */
    initialNoiseFloorDb: Float = -90f
) {
    data class Features(
        val nowMs: Long,
        val levelDb: Float,
        val voiceBandRatio: Float,
        val lowBandRatio: Float,
        val highBandRatio: Float,
        val zeroCrossingRate: Float,
        val spectralFlux: Float,
        val harmonicity: Float
    )

    data class Result(
        val speaking: Boolean,
        val vadSpeech: Boolean,
        val confidence: Float,
        val noiseFloorDb: Float,
        val snrDb: Float,
        val intensity: Float,
        val reason: String,
        val lastSpeechAtMs: Long = 0L,
        val releaseInMs: Long = 0L
    )

    var noiseFloorDb: Float =
        if (initialNoiseFloorDb > -90f) initialNoiseFloorDb else -65f
        private set

    private var speaking = false
    private var speakingSinceMs = 0L
    private var lastSpeechAtMs = -10_000L
    private var lastStrongSpeechAtMs = -10_000L
    private var candidateSinceMs = -1L
    private var candidateFrames = 0
    private var cooldownUntilMs = 0L
    private var confidenceEma = 0f
    private var intensity = 0f

    fun setNoiseFloor(db: Float) {
        if (db > -90f) noiseFloorDb = db.coerceIn(-85f, -38f)
    }

    fun reset() {
        speaking = false
        candidateSinceMs = -1L
        candidateFrames = 0
        confidenceEma = 0f
        intensity = 0f
    }

    /** Skor speech 0..1 dari kombinasi fitur (sebelum smoothing). */
    fun rawConfidence(f: Features): Pair<Float, String> {
        val snr = f.levelDb - noiseFloorDb
        val sensAdj = (sensitivity.coerceIn(0, 100) - 55) * 0.12f
        val rejectAdj = (noiseRejection.coerceIn(0, 100) - 55) * 0.10f
        // SNR: bicara pelan di atas lantai bising tetap terdeteksi.
        val snrScore = ((snr - 4f + sensAdj - rejectAdj) / 14f)
            .coerceIn(0f, 1f)
        val bandScore = ((f.voiceBandRatio - 0.25f) / 0.45f)
            .coerceIn(0f, 1f)
        // ZCR suara manusia umumnya ~0,02-0,25 pada 16 kHz.
        val zcrScore = when {
            f.zeroCrossingRate < 0.01f -> 0.2f
            f.zeroCrossingRate <= 0.28f -> 1f
            f.zeroCrossingRate <= 0.45f -> 0.5f
            else -> 0.1f
        }
        val harmScore = ((f.harmonicity - 0.25f) / 0.55f).coerceIn(0f, 1f)
        val fluxScore = (f.spectralFlux * 2.2f).coerceIn(0f, 1f)
        var score = 0.34f * snrScore + 0.22f * bandScore +
            0.18f * harmScore + 0.14f * zcrScore + 0.12f * fluxScore
        val reasons = mutableListOf<String>()
        if (snrScore > 0.5f) reasons += "SNR ${snr.toInt()}dB"
        if (bandScore > 0.5f) reasons += "pita suara"
        if (harmScore > 0.5f) reasons += "harmonik"
        if (fluxScore > 0.5f) reasons += "onset"
        // Penalti musik/game: bass dominan dan/atau hiss tinggi.
        val reject = noiseRejection.coerceIn(0, 100) / 100f
        if (f.lowBandRatio > 0.55f) {
            score *= 1f - 0.45f * reject
            reasons += "penalti bass"
        }
        if (f.highBandRatio > 0.45f && f.harmonicity < 0.35f) {
            score *= 1f - 0.35f * reject
            reasons += "penalti hiss"
        }
        if (f.voiceBandRatio < 0.20f) {
            score *= 1f - 0.40f * reject
            reasons += "di luar pita suara"
        }
        // Suara sangat keras dan harmonik tetap bicara walau
        // sebagian indikator lemah (mis. dekat mikrofon).
        if (snr > 26f && f.harmonicity > 0.45f) {
            score = maxOf(score, 0.75f)
        }
        return score.coerceIn(0f, 1f) to
            if (reasons.isEmpty()) "lemah" else reasons.joinToString("+")
    }

    fun update(f: Features): Result {
        val (raw, reason) = rawConfidence(f)
        // Temporal smoothing: naik cepat; turun lebih cepat bila
        // bukti speech benar-benar hilang agar release tidak tertahan.
        val k = when {
            raw > confidenceEma -> 0.55f
            raw < 0.20f -> 0.45f
            else -> 0.25f
        }
        confidenceEma += (raw - confidenceEma) * k
        val snr = f.levelDb - noiseFloorDb

        val onThreshold = 0.52f -
            (sensitivity.coerceIn(0, 100) - 55) * 0.002f +
            (noiseRejection.coerceIn(0, 100) - 55) * 0.0015f
        val offThreshold = onThreshold - 0.16f
        // Level yang praktis sama dengan noise floor bukan speech,
        // apa pun fitur spektralnya (mencegah Speaking tertahan
        // oleh ekor musik/kipas setelah pengguna berhenti).
        val vadSpeech = snr >= 3f && confidenceEma >=
            if (speaking) offThreshold else onThreshold

        if (!speaking) {
            if (vadSpeech) {
                if (candidateSinceMs < 0L) {
                    candidateSinceMs = f.nowMs
                    candidateFrames = 1
                } else {
                    candidateFrames++
                }
                val strongOnset = confidenceEma >= onThreshold + 0.28f
                val inCooldown = f.nowMs < cooldownUntilMs
                val minDurationOk = strongOnset ||
                    (candidateFrames >= 2 &&
                        f.nowMs - candidateSinceMs >= MIN_SPEECH_MS)
                if (minDurationOk && (!inCooldown || strongOnset)) {
                    speaking = true
                    speakingSinceMs = f.nowMs
                    lastSpeechAtMs = f.nowMs
                    lastStrongSpeechAtMs = f.nowMs
                    candidateSinceMs = -1L
                    candidateFrames = 0
                }
            } else {
                candidateSinceMs = -1L
                candidateFrames = 0
                // Noise floor belajar hanya saat jelas tidak bicara.
                // Bising konstan (flux rendah, tidak harmonik) boleh
                // menaikkan floor perlahan agar ruangan berisik
                // teradaptasi; suara bicara aktif tidak pernah
                // diikuti baseline.
                val steadyNoise = f.spectralFlux < 0.12f &&
                    f.harmonicity < 0.35f
                if (confidenceEma < 0.30f ||
                    (steadyNoise && confidenceEma < 0.50f)
                ) {
                    noiseFloorDb = when {
                        f.levelDb < noiseFloorDb ->
                            noiseFloorDb * 0.92f + f.levelDb * 0.08f
                        steadyNoise ->
                            noiseFloorDb * 0.99f + f.levelDb * 0.01f
                        f.levelDb < noiseFloorDb + 7f ->
                            noiseFloorDb * 0.9985f + f.levelDb * 0.0015f
                        else -> noiseFloorDb
                    }.coerceIn(-85f, -38f)
                }
            }
        } else {
            if (vadSpeech) {
                // Hanya speech kuat (di atas ambang ON) yang boleh
                // memperpanjang Speaking tanpa batas. Bukti lemah
                // (hysteresis off..on, mis. ekor musik) hanya boleh
                // menahan maksimal MAX_WEAK_EXTENSION_MS setelah
                // speech kuat terakhir, lalu release berjalan.
                if (confidenceEma >= onThreshold) {
                    lastSpeechAtMs = f.nowMs
                    lastStrongSpeechAtMs = f.nowMs
                } else if (f.nowMs - lastStrongSpeechAtMs <=
                    MAX_WEAK_EXTENSION_MS
                ) {
                    lastSpeechAtMs = f.nowMs
                }
                // Bising konstan saat Speaking menaikkan floor sangat
                // perlahan agar latar yang mengeras tidak menjadi
                // SNR tinggi selamanya; bicara aktif tidak diikuti
                // karena syaratnya flux rendah + tidak harmonik.
                if (f.spectralFlux < 0.12f && f.harmonicity < 0.35f &&
                    confidenceEma < onThreshold
                ) {
                    noiseFloorDb = (noiseFloorDb * 0.998f +
                        f.levelDb * 0.002f).coerceIn(-85f, -38f)
                }
            } else {
                val heldEnough =
                    f.nowMs - speakingSinceMs >= speechHoldMs.coerceAtLeast(0)
                val released =
                    f.nowMs - lastSpeechAtMs >= releaseDelayMs.coerceAtLeast(0)
                if (heldEnough && released) {
                    speaking = false
                    cooldownUntilMs = f.nowMs + COOLDOWN_MS
                }
            }
        }

        val target = if (speaking) {
            (0.35f + 0.65f * confidenceEma).coerceIn(0.35f, 1f)
        } else 0f
        val ik = if (target > intensity) 0.40f else 0.08f
        intensity += (target - intensity) * ik
        if (!speaking && intensity < 0.01f) intensity = 0f

        return Result(
            speaking = speaking,
            vadSpeech = vadSpeech,
            confidence = confidenceEma,
            noiseFloorDb = noiseFloorDb,
            snrDb = snr,
            intensity = intensity,
            reason = reason,
            lastSpeechAtMs = lastSpeechAtMs,
            releaseInMs = if (speaking) maxOf(
                0L, releaseDelayMs - (f.nowMs - lastSpeechAtMs)
            ) else 0L
        )
    }

    companion object {
        const val MIN_SPEECH_MS = 60L
        const val COOLDOWN_MS = 180L
        const val MAX_WEAK_EXTENSION_MS = 1200L
    }
}
