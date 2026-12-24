package com.reactivesticker.live

import kotlin.math.abs

/** Ekspresi yang didukung indikator blendshape MediaPipe. */
enum class CameraCandidate {
    NONE, HAPPY, LAUGHING, SURPRISED, SHOCKED,
    ANGRY, SAD, CONFUSED, BLINK, SLEEPY
}

/**
 * ExpressionAnalysisEngine: mengolah KOMBINASI 52 blendshape
 * MediaPipe Face Landmarker (bukan satu indikator), murni tanpa
 * Android agar bisa diuji simulasi terpisah.
 *
 * Ini bukan pembaca emosi: skor adalah kemiripan pola gerakan wajah
 * terhadap pola ekspresi, relatif terhadap baseline wajah netral
 * pengguna (kalibrasi personal). Ekspresi tanpa indikator cukup
 * kuat (Stunned, Excited, Smug, Shy, Embarrassed, Pout, Crying,
 * Bored, Tired, Dizzy) tetap manual, tidak dideteksi di sini.
 * Confused adalah yang paling lemah (asimetri alis + kemiringan
 * kepala) sehingga ambang dan durasi minimumnya paling ketat.
 *
 * Stabilitas temporal: EMA skor, hysteresis ambang masuk/keluar,
 * durasi minimum per ekspresi, expression hold, cooldown
 * pergantian, confidence dari skor + margin terhadap kandidat
 * kedua, dan detection-loss grace sebelum fallback. Semua durasi
 * dihitung dari timestamp aktual frame, bukan asumsi frame rate.
 * Baseline TIDAK berubah sendiri saat ekspresi aktif; hanya
 * berubah lewat kalibrasi eksplisit pengguna.
 */
class ExpressionAnalysisEngine(
    var sensitivity: Int = 55,
    var holdMs: Int = 800,
    /** Baseline blendshape wajah netral hasil kalibrasi. */
    var baseline: Map<String, Float> = emptyMap(),
    /**
     * Template ekspresi pribadi hasil Pindai Wajah: nama ekspresi
     * (HAPPY dst) -> rata-rata blendshape saat pengguna memfoto
     * ekspresi itu. Skor template digabung dengan skor aturan.
     */
    var templates: Map<String, Map<String, Float>> = emptyMap()
) {
    data class Sample(
        val nowMs: Long,
        val facePresent: Boolean,
        val blendshapes: Map<String, Float> = emptyMap(),
        /** Kemiringan kepala (roll) derajat dari landmark mata. */
        val headRollDeg: Float = 0f,
        /** Perkiraan yaw: -1 menoleh kiri .. 1 menoleh kanan. */
        val headYawRatio: Float = 0f,
        /** True saat Speaking/Manual: Blink tidak diaktifkan. */
        val blinkSuppressed: Boolean = false
    )

    data class Result(
        val expression: CameraCandidate,
        val candidate: CameraCandidate,
        val confidence: Float,
        val stability: Float,
        /** Skor EMA per ekspresi (untuk Expression Test Mode). */
        val scores: Map<CameraCandidate, Float>,
        val facePresent: Boolean,
        val reliable: Boolean
    )

    private var current: CameraCandidate = CameraCandidate.NONE
    private var currentSinceMs: Long = 0L
    private var lastChangeMs: Long = -10_000L
    private var candidate: CameraCandidate = CameraCandidate.NONE
    private var candidateSinceMs: Long = 0L
    private var candidateVotes: Int = 0
    private var lastFaceAtMs: Long = -10_000L
    private var lastEmaAtMs: Long = 0L
    private val emaScores = HashMap<CameraCandidate, Float>()
    private val recentAgreement = ArrayDeque<Boolean>()

    // Blink temporal + pola Sleepy.
    private var eyesArmedOpen = false
    private var openVotes = 0
    private var closedSinceMs: Long = -1L
    private var blinkUntilMs: Long = 0L
    /** Riwayat (timestamp, mata tertutup) untuk pola Sleepy. */
    private val eyeHistory = ArrayDeque<Pair<Long, Boolean>>()

    fun reset() {
        current = CameraCandidate.NONE
        candidate = CameraCandidate.NONE
        candidateVotes = 0
        emaScores.clear()
        recentAgreement.clear()
        eyesArmedOpen = false
        openVotes = 0
        closedSinceMs = -1L
        blinkUntilMs = 0L
        eyeHistory.clear()
        lastEmaAtMs = 0L
    }

    /** Nilai blendshape relatif baseline netral pengguna. */
    private fun rel(bs: Map<String, Float>, name: String): Float {
        val v = bs[name] ?: return 0f
        val base = baseline[name] ?: 0f
        return (v - base).coerceIn(0f, 1f)
    }

    private fun pair(bs: Map<String, Float>, left: String, right: String): Float =
        (rel(bs, left) + rel(bs, right)) / 2f

    /**
     * Skor mentah 0..1 per ekspresi dari kombinasi blendshape.
     * Gate: kombinasi wajib, satu indikator saja tidak cukup
     * (mis. mulut terbuka saja bukan Shocked/Surprised).
     */
    fun rawScores(s: Sample): Map<CameraCandidate, Float> {
        val bs = s.blendshapes
        val smile = pair(bs, "mouthSmileLeft", "mouthSmileRight")
        val cheekSquint = pair(bs, "cheekSquintLeft", "cheekSquintRight")
        val eyeSquint = pair(bs, "eyeSquintLeft", "eyeSquintRight")
        val eyeWide = pair(bs, "eyeWideLeft", "eyeWideRight")
        val browInnerUp = rel(bs, "browInnerUp")
        val browDown = pair(bs, "browDownLeft", "browDownRight")
        val jawOpen = rel(bs, "jawOpen")
        val mouthFrown = pair(bs, "mouthFrownLeft", "mouthFrownRight")
        val mouthPress = pair(bs, "mouthPressLeft", "mouthPressRight")
        val mouthShrugLower = rel(bs, "mouthShrugLower")
        val browAsym = abs(
            rel(bs, "browOuterUpLeft") - rel(bs, "browOuterUpRight")
        ) + abs(rel(bs, "browDownLeft") - rel(bs, "browDownRight"))
        val headTilt = (abs(s.headRollDeg) / 25f).coerceIn(0f, 1f)

        val happy = (0.70f * smile + 0.30f * cheekSquint) *
            (1f - 0.35f * jawOpen)
        val laughing = if (smile < 0.35f) 0.25f * smile else
            0.45f * smile + 0.35f * jawOpen + 0.20f * eyeSquint
        val surprisedIndicators = listOf(eyeWide, browInnerUp, jawOpen)
            .count { it >= 0.22f }
        val surprised = if (surprisedIndicators < 2)
            0.30f * maxOf(eyeWide, browInnerUp, jawOpen)
        else 0.35f * eyeWide + 0.30f * browInnerUp + 0.35f * jawOpen
        val shocked = if (eyeWide < 0.65f || browInnerUp < 0.55f ||
            jawOpen < 0.60f
        ) 0.35f * minOf(eyeWide, browInnerUp, jawOpen)
        else 0.40f * eyeWide + 0.25f * browInnerUp + 0.35f * jawOpen
        val angry = (0.45f * browDown + 0.25f * eyeSquint +
            0.30f * mouthPress) * (1f - 0.60f * smile)
        val sad = (0.40f * browInnerUp + 0.45f * mouthFrown +
            0.15f * mouthShrugLower) * (1f - 0.60f * smile) *
            (1f - 0.40f * jawOpen)
        val confused = if (browAsym < 0.25f) 0.30f * browAsym
        else 0.70f * (browAsym / 1.2f).coerceIn(0f, 1f) + 0.30f * headTilt

        val rule = mapOf(
            CameraCandidate.HAPPY to happy.coerceIn(0f, 1f),
            CameraCandidate.LAUGHING to laughing.coerceIn(0f, 1f),
            CameraCandidate.SURPRISED to surprised.coerceIn(0f, 1f),
            CameraCandidate.SHOCKED to shocked.coerceIn(0f, 1f),
            CameraCandidate.ANGRY to angry.coerceIn(0f, 1f),
            CameraCandidate.SAD to sad.coerceIn(0f, 1f),
            CameraCandidate.CONFUSED to confused.coerceIn(0f, 1f)
        )
        if (templates.isEmpty()) return rule
        // Skor template pribadi: kemiripan arah pola gerakan wajah
        // (delta dari baseline) dengan foto contoh pengguna, diskala
        // kekuatan gerakan relatif terhadap contohnya.
        return rule.mapValues { (candidate, ruleScore) ->
            val tpl = templates[candidate.name]
                ?: return@mapValues ruleScore
            maxOf(ruleScore, templateScore(bs, tpl))
        }
    }

    /**
     * Template pribadi paling mirip dengan wajah sekarang, untuk
     * ekspresi apa pun yang difoto pengguna di Pindai Wajah
     * (termasuk manual seperti Excited/Smug/Shy, Speaking, Blink).
     * IDLE dikecualikan: delta-nya nol, itu baseline.
     */
    fun bestTemplate(
        bs: Map<String, Float>
    ): Pair<String, Float>? {
        var best: Pair<String, Float>? = null
        for ((name, tpl) in templates) {
            if (name == "IDLE") continue
            val score = templateScore(bs, tpl)
            if (best == null || score > best.second) {
                best = name to score
            }
        }
        return best
    }

    private fun templateScore(
        bs: Map<String, Float>, tpl: Map<String, Float>
    ): Float {
        var dot = 0.0
        var curSq = 0.0
        var tplSq = 0.0
        for ((name, tplValue) in tpl) {
            val base = baseline[name] ?: 0f
            val t = (tplValue - base).toDouble()
            val c = ((bs[name] ?: 0f) - base).toDouble()
            dot += c * t
            curSq += c * c
            tplSq += t * t
        }
        if (curSq <= 0.0 || tplSq <= 0.0) return 0f
        val cos = dot / kotlin.math.sqrt(curSq * tplSq)
        val strength = minOf(
            1.0, kotlin.math.sqrt(curSq / tplSq)
        )
        val mapped = ((cos + 1.0) / 2.0).let { it * it }
        return (mapped * strength).toFloat().coerceIn(0f, 1f)
    }

    /** Ambang masuk per ekspresi, disesuaikan sensitivitas. */
    private fun onThreshold(e: CameraCandidate): Float {
        val sensAdj = (55 - sensitivity.coerceIn(0, 100)) * 0.002f
        val base = when (e) {
            CameraCandidate.HAPPY -> 0.42f
            CameraCandidate.LAUGHING -> 0.52f
            CameraCandidate.SURPRISED -> 0.45f
            CameraCandidate.SHOCKED -> 0.62f
            CameraCandidate.ANGRY -> 0.45f
            CameraCandidate.SAD -> 0.42f
            CameraCandidate.CONFUSED -> 0.55f
            CameraCandidate.SLEEPY -> 0.55f
            else -> 1f
        }
        return (base + sensAdj).coerceIn(0.25f, 0.85f)
    }

    private fun minDurationMs(e: CameraCandidate): Long = when (e) {
        CameraCandidate.SURPRISED, CameraCandidate.SHOCKED -> 200L
        CameraCandidate.HAPPY, CameraCandidate.LAUGHING -> 300L
        CameraCandidate.ANGRY, CameraCandidate.SAD -> 500L
        CameraCandidate.CONFUSED -> 700L
        CameraCandidate.SLEEPY -> 500L
        else -> 300L
    }

    fun update(s: Sample): Result {
        if (!s.facePresent) {
            // Detection loss recovery: tahan sebentar, lalu fallback.
            if (s.nowMs - lastFaceAtMs > FACE_LOSS_GRACE_MS) reset()
            return result(s, reliable = false)
        }
        lastFaceAtMs = s.nowMs
        val reliable = abs(s.headYawRatio) <= 1.2f &&
            abs(s.headRollDeg) <= 65f
        if (!reliable) {
            pushAgreement(false)
            return result(s, reliable = false)
        }

        updateEyes(s)

        // EMA skor per ekspresi, berbasis waktu (bukan per frame)
        // agar perilaku sama di 10 fps maupun 30 fps Full Tracking:
        // alpha lama 0,40 @100 ms setara tau ~180 ms.
        val raw = rawScores(s)
        val dtMs = if (lastEmaAtMs == 0L) 100L
        else (s.nowMs - lastEmaAtMs).coerceIn(1L, 500L)
        lastEmaAtMs = s.nowMs
        val emaAlpha = 1.0 - kotlin.math.exp(-dtMs / EMA_TAU_MS)
        for ((expr, score) in raw) {
            val prev = emaScores[expr]
            emaScores[expr] = if (prev == null) score
            else (prev + emaAlpha * (score - prev)).toFloat()
        }
        // Sleepy dari pola mata (bukan satu kedipan panjang).
        emaScores[CameraCandidate.SLEEPY] = sleepyScore(s.nowMs)

        val frameCandidate = pickCandidate()
        if (frameCandidate == candidate) {
            candidateVotes++
        } else {
            candidate = frameCandidate
            candidateSinceMs = s.nowMs
            candidateVotes = 1
        }
        pushAgreement(frameCandidate == current)

        if (candidate != current && candidateReady(s.nowMs)) {
            val heldLongEnough = current == CameraCandidate.NONE ||
                s.nowMs - currentSinceMs >= holdMs.coerceAtLeast(0)
            val cooldownDone = s.nowMs - lastChangeMs >= CHANGE_COOLDOWN_MS
            if (heldLongEnough && cooldownDone) {
                current = candidate
                currentSinceMs = s.nowMs
                lastChangeMs = s.nowMs
            }
        }
        return result(s, reliable = true)
    }

    private fun pickCandidate(): CameraCandidate {
        var best = CameraCandidate.NONE
        var bestScore = 0f
        for ((expr, score) in emaScores) {
            if (expr == CameraCandidate.BLINK) continue
            // Hysteresis: ekspresi aktif memakai ambang keluar
            // lebih rendah agar tidak berkedip di batas.
            val threshold = if (expr == current)
                onThreshold(expr) - HYSTERESIS else onThreshold(expr)
            if (score >= threshold && score > bestScore) {
                best = expr
                bestScore = score
            }
        }
        // Shocked adalah Surprised yang lebih kuat: bila keduanya
        // lolos, yang lebih spesifik (Shocked) menang.
        val shocked = emaScores[CameraCandidate.SHOCKED] ?: 0f
        if (best == CameraCandidate.SURPRISED &&
            shocked >= onThreshold(CameraCandidate.SHOCKED)
        ) {
            return CameraCandidate.SHOCKED
        }
        val laughing = emaScores[CameraCandidate.LAUGHING] ?: 0f
        if (best == CameraCandidate.HAPPY &&
            laughing >= onThreshold(CameraCandidate.LAUGHING)
        ) {
            return CameraCandidate.LAUGHING
        }
        return best
    }

    private fun candidateReady(nowMs: Long): Boolean {
        val duration = nowMs - candidateSinceMs
        return when (candidate) {
            CameraCandidate.NONE -> candidateVotes >= 3 && duration >= 300L
            CameraCandidate.BLINK -> false
            else -> candidateVotes >= 2 && duration >= minDurationMs(candidate)
        }
    }

    private fun updateEyes(s: Sample) {
        val blink = pair(s.blendshapes, "eyeBlinkLeft", "eyeBlinkRight")
        val blinkLeft = rel(s.blendshapes, "eyeBlinkLeft")
        val blinkRight = rel(s.blendshapes, "eyeBlinkRight")
        val bothClosed = blinkLeft >= 0.55f && blinkRight >= 0.55f
        val bothOpen = blinkLeft <= 0.30f && blinkRight <= 0.30f
        eyeHistory.addLast(s.nowMs to bothClosed)
        while (eyeHistory.isNotEmpty() &&
            s.nowMs - eyeHistory.first().first > SLEEPY_WINDOW_MS
        ) {
            eyeHistory.removeFirst()
        }
        when {
            bothOpen -> {
                if (closedSinceMs >= 0L) {
                    val closedDuration = s.nowMs - closedSinceMs
                    if (eyesArmedOpen && !s.blinkSuppressed &&
                        closedDuration in 40L..500L
                    ) {
                        blinkUntilMs = s.nowMs + BLINK_SHOW_MS
                    }
                    closedSinceMs = -1L
                }
                openVotes++
                if (openVotes >= 2) eyesArmedOpen = true
            }
            bothClosed -> {
                openVotes = 0
                if (closedSinceMs < 0L) closedSinceMs = s.nowMs
                if (s.nowMs - closedSinceMs > 500L) eyesArmedOpen = false
            }
            else -> openVotes = 0
        }
        // Skor blink sesaat untuk debug/test mode.
        emaScores[CameraCandidate.BLINK] = blink
    }

    /**
     * Sleepy: pola mata tertutup/menyipit berulang atau dominan
     * dalam jendela 3 detik. Satu kedipan panjang saja tidak cukup:
     * perlu proporsi tertutup tinggi DAN rentang pengamatan cukup,
     * atau beberapa penutupan panjang terpisah.
     */
    private fun sleepyScore(nowMs: Long): Float {
        if (eyeHistory.size < 8) return 0f
        val span = nowMs - eyeHistory.first().first
        if (span < 1800L) return 0f
        val closedRatio = eyeHistory.count { it.second }.toFloat() /
            eyeHistory.size
        var closures = 0
        var wasClosed = false
        for ((_, closed) in eyeHistory) {
            if (closed && !wasClosed) closures++
            wasClosed = closed
        }
        return when {
            closedRatio >= 0.65f -> 0.55f + 0.45f * closedRatio
            closedRatio >= 0.45f && closures >= 3 -> 0.65f
            else -> closedRatio * 0.5f
        }.coerceIn(0f, 1f)
    }

    private fun pushAgreement(agree: Boolean) {
        recentAgreement.addLast(agree)
        while (recentAgreement.size > 16) recentAgreement.removeFirst()
    }

    private fun result(s: Sample, reliable: Boolean): Result {
        val showing = if (s.nowMs < blinkUntilMs && !s.blinkSuppressed)
            CameraCandidate.BLINK else current
        val sorted = emaScores.entries
            .filter { it.key != CameraCandidate.BLINK }
            .sortedByDescending { it.value }
        val top = sorted.getOrNull(0)?.value ?: 0f
        val second = sorted.getOrNull(1)?.value ?: 0f
        val confidence = when (showing) {
            CameraCandidate.BLINK -> 0.9f
            CameraCandidate.NONE ->
                (1f - top).coerceIn(0f, 1f)
            else -> {
                val own = emaScores[showing] ?: 0f
                (0.65f * own + 0.35f * (own - second).coerceIn(0f, 1f))
                    .coerceIn(0f, 1f)
            }
        }
        val stability = if (recentAgreement.isEmpty()) 0f
        else recentAgreement.count { it }.toFloat() / recentAgreement.size
        return Result(
            expression = showing,
            candidate = candidate,
            confidence = confidence,
            stability = stability,
            scores = emaScores.toMap(),
            facePresent = s.facePresent,
            reliable = reliable
        )
    }

    companion object {
        const val EMA_TAU_MS = 180.0
        const val HYSTERESIS = 0.12f
        const val FACE_LOSS_GRACE_MS = 900L
        const val CHANGE_COOLDOWN_MS = 600L
        const val BLINK_SHOW_MS = 200L
        const val SLEEPY_WINDOW_MS = 3000L

        /** Blendshape yang disimpan sebagai baseline kalibrasi. */
        val CALIBRATION_BLENDSHAPES = listOf(
            "mouthSmileLeft", "mouthSmileRight",
            "cheekSquintLeft", "cheekSquintRight",
            "eyeSquintLeft", "eyeSquintRight",
            "eyeWideLeft", "eyeWideRight", "browInnerUp",
            "browDownLeft", "browDownRight",
            "browOuterUpLeft", "browOuterUpRight",
            "jawOpen", "mouthFrownLeft", "mouthFrownRight",
            "mouthPressLeft", "mouthPressRight", "mouthShrugLower",
            "eyeBlinkLeft", "eyeBlinkRight"
        )
    }
}
