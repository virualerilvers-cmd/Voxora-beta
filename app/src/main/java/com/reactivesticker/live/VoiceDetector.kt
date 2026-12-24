package com.reactivesticker.live

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deteksi suara streamer 2.0 dari satu AudioRecord yang sama
 * (tidak ada microphone capture kedua).
 *
 * - Sumber VOICE_COMMUNICATION; NoiseSuppressor, AcousticEchoCanceler,
 *   dan AutomaticGainControl diaktifkan bila perangkat menyediakan
 *   dan belum aktif (statusnya dilaporkan di Audio Debug Panel).
 *   AEC memakai referensi playback internal perangkat; ia tidak
 *   menghilangkan semua suara media dari speaker sendiri, dan
 *   internal audio capture (MediaProjection) tidak dipakai.
 * - Fitur per frame 32 ms tanpa alokasi objek di loop: RMS dB,
 *   rasio energi subband (<300 / 300-3400 / >3400 Hz) via FFT
 *   512 titik dengan buffer dipakai ulang, Zero Crossing Rate,
 *   spectral flux, dan harmonicity autokorelasi.
 * - Keputusan di [VoiceAnalysisEngine]: adaptive noise floor,
 *   VAD kombinasi fitur, hysteresis, minimum speech duration,
 *   speech hold, release delay, cooldown.
 *
 * Privasi: audio diproses lokal per frame, tidak direkam,
 * disimpan, atau diunggah.
 */
class VoiceDetector(private val context: android.content.Context) {

    @Volatile var sensitivity = Settings.DEFAULT_SENSITIVITY
    @Volatile var holdMs = Settings.DEFAULT_HOLD_MS
    @Volatile var noiseRejection = 55
    @Volatile var speechHoldMs = 350
    @Volatile var agcEnabled = true
    @Volatile var calibrationFloorDb = -90f

    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var gainControl: AutomaticGainControl? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val sampleRate = 16000
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            AppState.audioStatus = "Mikrofon tidak tersedia di perangkat ini"
            return false
        }
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(
                    if (Settings.shareMicEnabled(context))
                        MediaRecorder.AudioSource.MIC
                    else MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 8192))
                .build()
        } catch (e: Exception) {
            AppState.audioStatus = "Gagal membuka mikrofon: ${e.message}"
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            AppState.audioStatus = "Mikrofon gagal diinisialisasi"
            rec.release()
            return false
        }
        record = rec
        val effects = mutableListOf<String>()
        if (Settings.shareMicEnabled(context)) {
            effects += "mode berbagi mic (tanpa NS/AEC)"
        } else {
            noiseSuppressor = createEffect(
                NoiseSuppressor.isAvailable(), "NS", effects
            ) { NoiseSuppressor.create(rec.audioSessionId) }
            echoCanceler = createEffect(
                AcousticEchoCanceler.isAvailable(), "AEC", effects
            ) { AcousticEchoCanceler.create(rec.audioSessionId) }
        }
        gainControl = if (agcEnabled) {
            createEffect(
                AutomaticGainControl.isAvailable(), "AGC", effects
            ) { AutomaticGainControl.create(rec.audioSessionId) }
        } else {
            effects += "AGC mati (preset/pengaturan)"
            null
        }
        AppState.activeAudioEffects = effects.joinToString(", ")
        AppState.audioStatus =
            "Mikrofon berjalan (${AppState.activeAudioEffects})"
        running = true
        rec.startRecording()
        thread = Thread({ loop(rec, sampleRate) }, "voice-detector").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun <T : android.media.audiofx.AudioEffect> createEffect(
        available: Boolean, name: String, report: MutableList<String>,
        create: () -> T?
    ): T? {
        if (!available) {
            report += "$name tidak tersedia"
            return null
        }
        return try {
            val effect = create()
            if (effect == null) {
                report += "$name gagal dibuat"
                null
            } else {
                if (!effect.enabled) effect.enabled = true
                report += "$name aktif"
                effect
            }
        } catch (e: Exception) {
            report += "$name error"
            null
        }
    }

    fun stop() {
        running = false
        try { record?.stop() } catch (_: Exception) {}
        try { thread?.join(300) } catch (_: Exception) {}
        thread = null
        record?.release(); record = null
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { gainControl?.release() } catch (_: Exception) {}
        noiseSuppressor = null; echoCanceler = null; gainControl = null
        AppState.intensity = 0f
        AppState.speaking = false
        AppState.vadState = "Idle"
        AppState.speechConfidence = 0f
        AppState.audioStatus = "Mikrofon berhenti"
    }

    private fun loop(rec: AudioRecord, sampleRate: Int) {
        val frameSize = 512
        val buffer = ShortArray(frameSize)
        val samples = FloatArray(frameSize)
        val re = DoubleArray(frameSize)
        val im = DoubleArray(frameSize)
        val prevMag = FloatArray(frameSize / 2)
        var havePrevMag = false
        val engine = VoiceAnalysisEngine(
            initialNoiseFloorDb = calibrationFloorDb
        )
        var calibrationSum = 0.0
        var calibrationFrames = 0
        var latencyEma = 0f
        var lastLogAtMs = 0L
        val segFrames = mutableListOf<FloatArray>()
        var segQuietFrames = 0
        var lockedSounds = SoundLock.allLocked(context)
        var lockedReloadAtMs = 0L
        var exitedUnexpectedly = false
        try {
        while (running) {
            val read = try {
                rec.read(buffer, 0, frameSize)
            } catch (e: Exception) {
                break
            }
            if (read <= 0) {
                if (read < 0) break else continue
            }
            val frameStartNs = System.nanoTime()
            val count = minOf(read, frameSize)
            var sumSq = 0.0
            var crossings = 0
            for (i in 0 until count) {
                val v = buffer[i] / 32768f
                samples[i] = v
                sumSq += v.toDouble() * v
                if (i > 0 && (samples[i - 1] < 0f) != (v < 0f)) crossings++
            }
            val rms = sqrt(sumSq / count)
            val levelDb =
                if (rms > 1e-7) (20 * log10(rms)).toFloat() else -90f
            val zcr = crossings.toFloat() / count
            for (i in 0 until frameSize) {
                val window = 0.5 - 0.5 * cos(2 * Math.PI * i / (frameSize - 1))
                re[i] = (if (i < count) samples[i].toDouble() else 0.0) * window
                im[i] = 0.0
            }
            fft(re, im)
            val binHz = sampleRate.toDouble() / frameSize
            var low = 0.0; var voice = 0.0; var high = 0.0; var total = 0.0
            var fluxSum = 0.0; var magSum = 0.0
            for (bin in 2 until frameSize / 2) {
                val power = re[bin] * re[bin] + im[bin] * im[bin]
                total += power
                when (val freq = bin * binHz) {
                    in 0.0..300.0 -> low += power
                    in 300.0..3400.0 -> voice += power
                    else -> high += power
                }
                val mag = sqrt(power).toFloat()
                if (havePrevMag) {
                    val diff = mag - prevMag[bin]
                    if (diff > 0f) fluxSum += diff
                }
                magSum += mag
                prevMag[bin] = mag
            }
            havePrevMag = true
            val flux = if (magSum > 1e-9) (fluxSum / magSum).toFloat() else 0f
            val voiceRatio = if (total > 1e-12) (voice / total).toFloat() else 0f
            val lowRatio = if (total > 1e-12) (low / total).toFloat() else 0f
            val highRatio = if (total > 1e-12) (high / total).toFloat() else 0f
            val harmonicity = harmonicity(samples, count)

            if (AppState.micCalibrationRequested) {
                calibrationSum += levelDb
                calibrationFrames++
                AppState.micCalibrationStatus =
                    "Kalibrasi mikrofon… tetap tenang " +
                        "($calibrationFrames/60 frame)"
                if (calibrationFrames >= 60) {
                    val floor = (calibrationSum / calibrationFrames).toFloat()
                    Settings.save(context, micCalibrationFloorDb = floor)
                    calibrationFloorDb = floor
                    engine.setNoiseFloor(floor)
                    AppState.micCalibrationRequested = false
                    calibrationSum = 0.0
                    calibrationFrames = 0
                    AppState.micCalibrationStatus =
                        "Kalibrasi mikrofon tersimpan " +
                            "(noise floor ${"%.0f".format(floor)} dB)."
                }
            }

            engine.sensitivity = sensitivity
            engine.noiseRejection = noiseRejection
            engine.speechHoldMs = speechHoldMs
            engine.releaseDelayMs = holdMs
            val result = engine.update(
                VoiceAnalysisEngine.Features(
                    nowMs = System.currentTimeMillis(),
                    levelDb = levelDb,
                    voiceBandRatio = voiceRatio,
                    lowBandRatio = lowRatio,
                    highBandRatio = highRatio,
                    zeroCrossingRate = zcr,
                    spectralFlux = flux,
                    harmonicity = harmonicity
                )
            )
            val latencyMs = (System.nanoTime() - frameStartNs) / 1_000_000f
            latencyEma = if (latencyEma == 0f) latencyMs
            else latencyEma * 0.9f + latencyMs * 0.1f
            // Lock Suara: kumpulkan segmen suara keras, cocokkan
            // sidik jarinya dengan contoh terkunci per sticker.
            val segNowMs = System.currentTimeMillis()
            if (segNowMs - lockedReloadAtMs > 5000L) {
                lockedReloadAtMs = segNowMs
                lockedSounds = SoundLock.allLocked(context)
            }
            if (lockedSounds.isNotEmpty() &&
                Settings.soundLockEnabled(context)
            ) {
                if (levelDb > -38f) {
                    val mags = FloatArray(frameSize / 2) { bin ->
                        sqrt(re[bin] * re[bin] + im[bin] * im[bin])
                            .toFloat()
                    }
                    segFrames += SoundLock.bandEnergies(mags)
                    segQuietFrames = 0
                    if (segFrames.size > 60) segFrames.removeAt(0)
                } else if (segFrames.isNotEmpty()) {
                    segQuietFrames++
                    if (segQuietFrames >= 8) {
                        val emb = SoundLock.embedding(segFrames)
                        segFrames.clear()
                        segQuietFrames = 0
                        if (emb != null) {
                            val sens = Settings
                                .soundLockSensitivity(context)
                            val threshold = 0.92f - sens / 100f * 0.35f
                            var bestExpr: Expression? = null
                            var bestScore = 0f
                            for ((expr, samplesList) in lockedSounds) {
                                for (sample in samplesList) {
                                    val score = SoundLock
                                        .similarity(emb, sample)
                                    if (score > bestScore) {
                                        bestScore = score
                                        bestExpr = expr
                                    }
                                }
                            }
                            AppState.soundLockStatus =
                                "Kemiripan terakhir " +
                                    "${(bestScore * 100).toInt()}% " +
                                    "(ambang ${(threshold * 100).toInt()}%)"
                            if (bestExpr != null &&
                                bestScore >= threshold
                            ) {
                                AppState.soundExpressionName =
                                    bestExpr.name
                                AppState.soundUntilElapsedMs =
                                    android.os.SystemClock
                                        .elapsedRealtime() +
                                        Settings.expressionHoldMs(context)
                                            .coerceAtLeast(800)
                            }
                        }
                    }
                }
            }
            AppState.levelDb = levelDb
            AppState.voiceRatio = voiceRatio
            AppState.speaking = result.speaking
            AppState.intensity = result.intensity
            AppState.noiseFloorDb = result.noiseFloorDb
            AppState.speechConfidence = result.confidence
            AppState.vadState = when {
                result.speaking && result.vadSpeech -> "Speaking"
                result.speaking -> "Speaking (hold/release)"
                result.vadSpeech -> "Kandidat bicara"
                else -> "Idle"
            }
            AppState.voiceLatencyMs = latencyEma
            AppState.voiceReason = result.reason
            AppState.zeroCrossingRate = zcr
            AppState.spectralFlux = flux
            AppState.lastSpeechAtMs = result.lastSpeechAtMs
            AppState.releaseInMs = result.releaseInMs
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastLogAtMs >= 1000L) {
                lastLogAtMs = nowMs
                Log.d(
                    "VoxoraVoice",
                    "rms=${"%.0f".format(levelDb)}dB " +
                        "floor=${"%.0f".format(result.noiseFloorDb)}dB " +
                        "conf=${"%.2f".format(result.confidence)} " +
                        "vad=${AppState.vadState} " +
                        "lastSpeech=${result.lastSpeechAtMs} " +
                        "releaseIn=${result.releaseInMs}ms " +
                        "expr=${AppState.activeExpressionName}"
                )
            }
        }
        } catch (e: Exception) {
            exitedUnexpectedly = true
            AppState.detectionError = "Voice thread error: ${e.message}"
            Log.e("VoxoraVoice", "loop error", e)
        } finally {
            // Thread mati tidak boleh meninggalkan Speaking macet.
            if (running || exitedUnexpectedly) {
                AppState.speaking = false
                AppState.intensity = 0f
                AppState.vadState = "Idle"
                AppState.speechConfidence = 0f
                if (exitedUnexpectedly) {
                    AppState.audioStatus =
                        "Mikrofon berhenti tak terduga; mulai ulang Voxora"
                }
            }
            running = false
        }
    }

    private fun harmonicity(samples: FloatArray, count: Int): Float {
        var energy = 0.0
        for (i in 0 until count) energy += samples[i].toDouble() * samples[i]
        if (energy < 1e-9) return 0f
        var best = 0.0
        val maxLag = minOf(200, count / 2)
        for (lag in 40..maxLag) {
            var corr = 0.0
            for (i in 0 until count - lag) {
                corr += samples[i].toDouble() * samples[i + lag]
            }
            val normalized = corr / energy
            if (normalized > best) best = normalized
        }
        return best.toFloat().coerceIn(0f, 1f)
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * Math.PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0
                var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr - im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi + im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val nextWr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
