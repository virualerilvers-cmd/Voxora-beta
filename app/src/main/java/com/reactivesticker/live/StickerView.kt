package com.reactivesticker.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/**
 * Avatar/sticker overlay. Tanpa efek Glow (dihapus pada Expression
 * Quality Upgrade): yang digambar hanya PNG ekspresi (atau sticker
 * bawaan prosedural sebagai fallback terakhir).
 *
 * [intensityTarget] 0..1 berasal dari VoiceDetector; dipakai hanya
 * untuk membesar sedikit saat Speaking, dihaluskan agar natural.
 */
class StickerView(context: Context) : View(context) {

    @Volatile var intensityTarget = 0f
    private var intensity = 0f

    /** True saat suara terdeteksi; target opacity naik ke Speaking. */
    @Volatile var speakingTarget = false

    /** Opacity reaktif suara; mati berarti menetap di Speaking Opacity. */
    @Volatile var reactiveOpacityEnabled = true

    /** Opacity saat Idle (persen, rendah). */
    @Volatile var idleOpacityPercent = Settings.DEFAULT_IDLE_OPACITY

    /** Opacity saat Speaking (persen); efektifnya tidak di bawah Idle. */
    @Volatile var speakingOpacityPercent = Settings.DEFAULT_SPEAKING_OPACITY

    /** Durasi transisi naik Idle -> Speaking (ms). */
    @Volatile var transitionInMs = Settings.DEFAULT_TRANSITION_IN_MS

    /** Durasi transisi turun Speaking -> Idle (ms). */
    @Volatile var transitionOutMs = Settings.DEFAULT_TRANSITION_OUT_MS

    /** Kurva fade: Eksponensial/Halus/Linear/Cepat di awal/akhir. */
    @Volatile var fadeCurve = "Eksponensial"

    /** Tahan di Speaking sebelum fade-out mulai (ms). */
    @Volatile var fadeOutDelayMs = 0

    /** Membesar saat Speaking (persen). */
    @Volatile var speakingPulsePercent = 8
    @Volatile var shakeEnabled = true
    @Volatile var shakeStyle = "Goyang Napas"
    @Volatile var shakeStrength = 35
    @Volatile var jumpEnabled = true
    @Volatile var jumpStrength = 40
    @Volatile var idleRotationEnabled = true
    private var prevExpression: Expression? = null
    private var prevBitmap: Bitmap? = null
    private var transitionStartMs = 0L
    private var idleVariant: Expression = Expression.IDLE
    private var nextIdleSwitchMs = 0L

    private var currentOpacity = -1f // persen; -1 = belum diinisialisasi
    private var lastFrameNs = 0L
    private var speakingStoppedAtMs = 0L
    // Segmen animasi kurva (selain Eksponensial).
    private var segmentFrom = -1f
    private var segmentTarget = -1f
    private var segmentStartMs = 0L
    private var segmentFraction = 1f

    /**
     * Bitmap ekspresi yang sudah didekode (cache dari OverlayService).
     * Kunci yang tidak ada berarti asetnya belum diimpor.
     */
    @Volatile var expressionBitmaps: Map<Expression, Bitmap> = emptyMap()

    /** PNG lama (sebelum Phase 1); fallback Idle bila idle.png belum ada. */
    @Volatile var legacyBitmap: Bitmap? = null

    @Volatile var autoBlinkEnabled = true

    private val expressionManager = ExpressionStateManager()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val darkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 43, 46)
        style = Paint.Style.FILL
    }
    private val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 150, 130)
        style = Paint.Style.FILL
    }
    private val smilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 43, 46)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(52, 168, 110)
        style = Paint.Style.FILL
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val target = intensityTarget.coerceIn(0f, 1f)
        val k = if (target > intensity) 0.22f else 0.045f
        intensity += (target - intensity) * k

        // Opacity reaktif suara (Tahap 6):
        // - Idle: sticker diam di Idle Opacity (rendah).
        // - Suara terdeteksi: opacity naik smooth ke Speaking Opacity
        //   lalu MENETAP di sana selama suara ada. Tidak ada loop/ayunan.
        // - Suara berhenti: opacity turun smooth kembali ke Idle.
        // - Suara kembali di tengah transisi turun: arah berbalik dari
        //   nilai opacity saat itu juga, tanpa lompatan, karena yang
        //   dianimasikan adalah nilai opacity berjalan menuju target.
        // Speaking efektif tidak pernah di bawah Idle (anti-terbalik).
        val nowNs = System.nanoTime()
        val dtMs = if (lastFrameNs == 0L) 16f
            else ((nowNs - lastFrameNs) / 1_000_000f).coerceIn(0f, 100f)
        lastFrameNs = nowNs

        val idle = idleOpacityPercent.coerceIn(0, 100).toFloat()
        val speaking = maxOf(idle, speakingOpacityPercent.coerceIn(0, 100).toFloat())
        val nowMs = android.os.SystemClock.elapsedRealtime()
        // Delay fade-out: setelah suara berhenti, tahan dulu di
        // opacity berjalan selama fadeOutDelayMs sebelum turun.
        // Suara kembali membatalkan delay.
        if (speakingTarget || !reactiveOpacityEnabled) {
            speakingStoppedAtMs = 0L
        } else if (speakingStoppedAtMs == 0L && currentOpacity > idle + 0.05f) {
            speakingStoppedAtMs = nowMs
        }
        val holdingForDelay = reactiveOpacityEnabled && !speakingTarget &&
            fadeOutDelayMs > 0 && speakingStoppedAtMs > 0L &&
            nowMs - speakingStoppedAtMs < fadeOutDelayMs
        val opacityTarget = when {
            !reactiveOpacityEnabled -> speaking
            speakingTarget -> speaking
            holdingForDelay -> currentOpacity.coerceAtLeast(idle)
            else -> idle
        }
        if (currentOpacity < 0f) currentOpacity = opacityTarget
        val durationMs = if (opacityTarget > currentOpacity)
            transitionInMs else transitionOutMs
        if (durationMs <= 0 || opacityTarget == currentOpacity) {
            currentOpacity = opacityTarget
            segmentTarget = opacityTarget
        } else if (fadeCurve == "Eksponensial") {
            // Peluruhan eksponensial berbasis waktu; tau = durasi/3
            // membuat transisi mencapai ~95% dalam durasi yang diatur,
            // konsisten di semua refresh rate layar.
            val tauMs = durationMs / 3f
            val ok = 1f - kotlin.math.exp(-dtMs / tauMs)
            currentOpacity += (opacityTarget - currentOpacity) * ok
            if (kotlin.math.abs(opacityTarget - currentOpacity) < 0.1f) {
                currentOpacity = opacityTarget
            }
            segmentTarget = -1f
        } else {
            // Kurva segmen: durasi diskalakan jarak tempuh terhadap
            // rentang Idle-Speaking, jadi berbalik arah di tengah
            // tetap proporsional tanpa lompatan.
            if (segmentTarget != opacityTarget) {
                segmentFrom = currentOpacity
                segmentTarget = opacityTarget
                segmentStartMs = nowMs
                val fullRange = maxOf(1f, speaking - idle)
                segmentFraction =
                    (kotlin.math.abs(opacityTarget - currentOpacity) /
                        fullRange).coerceIn(0.05f, 1f)
            }
            val segDuration = maxOf(1f, durationMs * segmentFraction)
            val p = ((nowMs - segmentStartMs) / segDuration)
                .coerceIn(0f, 1f)
            val eased = when (fadeCurve) {
                "Linear" -> p
                "Cepat di awal" -> 1f - (1f - p) * (1f - p)
                "Cepat di akhir" -> p * p
                else -> p * p * (3f - 2f * p) // Halus (smoothstep)
            }
            currentOpacity =
                segmentFrom + (opacityTarget - segmentFrom) * eased
            if (p >= 1f) currentOpacity = opacityTarget
        }
        val imageAlpha = (255 * currentOpacity / 100f).toInt().coerceIn(0, 255)

        val manualActive = AppState.manualExpressionName != null &&
            android.os.SystemClock.elapsedRealtime() < AppState.manualUntilElapsedMs
        val blinkPossible = autoBlinkEnabled && !speakingTarget && !manualActive &&
            expressionBitmaps.containsKey(Expression.BLINK)
        if (kotlin.math.abs(target - intensity) > 0.002f || intensity > 0.002f ||
            kotlin.math.abs(opacityTarget - currentOpacity) > 0.05f ||
            holdingForDelay || blinkPossible || manualActive ||
            shakeEnabled || jumpEnabled
        ) {
            postInvalidateOnAnimation()
        }

        val cx = width / 2f
        val cy = height / 2f
        // Geometri dipertahankan sama seperti sebelum Glow dihapus
        // agar ukuran avatar yang sudah diatur pengguna tidak berubah.
        val baseRadius = min(width, height) * 0.30f
        // Membesar saat speaking, besarnya diatur pengguna (0-25%).
        val scale = 1f + (speakingPulsePercent.coerceIn(0, 25) / 100f) *
            intensity
        val r = baseRadius * scale

        // Ekspresi dipilih ExpressionStateManager (terpisah dari
        // VoiceDetector). Fallback: ekspresi diminta -> Idle ->
        // PNG lama -> sticker bawaan prosedural di bawah.
        // Pergantian ekspresi tidak menyentuh opacity.
        val manualExpr = if (manualActive)
            Expression.fromName(AppState.manualExpressionName) else null
        val cameraExpr = Expression.fromName(AppState.cameraExpressionName)
        fun hasAsset(e: Expression?): Boolean = e != null &&
            Expression.fallbackChain(e).any { expressionBitmaps.containsKey(it) }
        var expression = expressionManager.update(
            nowMs = android.os.SystemClock.elapsedRealtime(),
            speaking = speakingTarget,
            manualExpression = manualExpr,
            hasManualAsset = hasAsset(manualExpr),
            cameraExpression = cameraExpr,
            hasCameraAsset = hasAsset(cameraExpr),
            autoBlinkEnabled = autoBlinkEnabled,
            hasBlinkAsset = expressionBitmaps.containsKey(Expression.BLINK)
        )
        // Lock Suara menang atas Speaking/kamera, kalah dari manual.
        val soundExpr = Expression.fromName(AppState.soundExpressionName)
        if (!manualActive && soundExpr != null &&
            android.os.SystemClock.elapsedRealtime() <
            AppState.soundUntilElapsedMs && hasAsset(soundExpr)
        ) {
            expression = soundExpr
        }
        // Sumber aktif untuk Detection Debug.
        val source = when {
            manualExpr != null && hasAsset(manualExpr) -> "Manual Override"
            speakingTarget -> "Voice Detection"
            cameraExpr != null && hasAsset(cameraExpr) -> "Camera Detection"
            expression == Expression.BLINK -> "Automatic Blink"
            else -> "Idle"
        }
        if (AppState.activeExpressionName != expression.name) {
            AppState.activeExpressionName = expression.name
            AppState.lastStateChangeMs =
                android.os.SystemClock.elapsedRealtime()
        }
        if (AppState.activeDetectionSource != source) {
            AppState.activeDetectionSource = source
        }
        // Fallback berantai: ekspresi diminta -> ekspresi terdekat
        // -> Idle -> PNG lama -> prosedural. Posisi tengah dan
        // ukuran kanvas konsisten, avatar tidak bergeser.
        // Varian Idle 1-8 bergantian acak tiap 4-7 detik saat Idle.
        val effectiveExpression = if (expression == Expression.IDLE) {
            val variants = listOf(
                Expression.IDLE, Expression.IDLE2, Expression.IDLE3,
                Expression.IDLE4, Expression.IDLE5, Expression.IDLE6,
                Expression.IDLE7, Expression.IDLE8
            ).filter { expressionBitmaps.containsKey(it) }
            if (idleRotationEnabled && variants.size > 1 &&
                android.os.SystemClock.elapsedRealtime() >=
                nextIdleSwitchMs
            ) {
                idleVariant = variants.filter { it != idleVariant }
                    .random()
                nextIdleSwitchMs =
                    android.os.SystemClock.elapsedRealtime() +
                        (4000..7000).random()
            }
            if (idleVariant in variants) idleVariant
            else Expression.IDLE
        } else expression
        val activeBitmap = Expression.fallbackChain(effectiveExpression)
            .firstNotNullOfOrNull { expressionBitmaps[it] }
            ?: legacyBitmap
        // Gambar digambar utuh, rasio aspek dipertahankan (tidak
        // diregangkan), posisi tengah konsisten antar ekspresi.
        // Transisi ekspresi: crossfade 150 ms + loncat kecil.
        val nowAnimMs = android.os.SystemClock.elapsedRealtime()
        if (prevExpression != null &&
            prevExpression != effectiveExpression
        ) {
            transitionStartMs = nowAnimMs
        }
        val transP = ((nowAnimMs - transitionStartMs) / 250f)
            .coerceIn(0f, 1f)
        // Shake hanya saat Idle dan tidak bicara.
        var shakeX = 0f
        var shakeY = 0f
        val idleFamily = effectiveExpression in listOf(
            Expression.IDLE, Expression.IDLE2, Expression.IDLE3,
            Expression.IDLE4, Expression.IDLE5, Expression.IDLE6,
            Expression.IDLE7, Expression.IDLE8
        )
        if (shakeEnabled && idleFamily && !speakingTarget) {
            val amp = r * 0.06f * shakeStrength.coerceIn(0, 100) / 100f
            val t = nowAnimMs / 1000.0
            if (shakeStyle == "Getar Halus") {
                shakeX = (kotlin.math.sin(t * 28.0) * amp * 0.5)
                    .toFloat()
                shakeY = (kotlin.math.cos(t * 23.0) * amp * 0.5)
                    .toFloat()
            } else {
                shakeX = (kotlin.math.sin(t * 1.6) * amp).toFloat()
                shakeY = (kotlin.math.sin(t * 3.2) * amp * 0.35)
                    .toFloat()
            }
        }
        var jumpY = 0f
        var jumpScale = 1f
        if (jumpEnabled && transP < 1f && prevExpression != null) {
            val amp = r * 0.22f * jumpStrength.coerceIn(0, 100) / 100f
            jumpY = -kotlin.math.sin(transP * Math.PI).toFloat() * amp
            jumpScale = 1f + kotlin.math.sin(transP * Math.PI)
                .toFloat() * 0.05f * jumpStrength / 100f
        }
        val drawCx = cx + shakeX
        val drawCy = cy + shakeY + jumpY
        val drawR = r * jumpScale
        activeBitmap?.let { bmp ->
            fun drawBmp(b: Bitmap, alpha: Int) {
                val maxSide = drawR * 2f
                val ratio = min(maxSide / b.width, maxSide / b.height)
                val w = b.width * ratio
                val h = b.height * ratio
                bitmapPaint.alpha = alpha.coerceIn(0, 255)
                canvas.drawBitmap(
                    b, null,
                    RectF(
                        drawCx - w / 2f, drawCy - h / 2f,
                        drawCx + w / 2f, drawCy + h / 2f
                    ),
                    bitmapPaint
                )
            }
            val fadeP = ((nowAnimMs - transitionStartMs) / 150f)
                .coerceIn(0f, 1f)
            val old = prevBitmap
            if (old != null && old !== bmp && fadeP < 1f) {
                drawBmp(old, (imageAlpha * (1f - fadeP)).toInt())
                drawBmp(bmp, (imageAlpha * fadeP).toInt())
            } else {
                drawBmp(bmp, imageAlpha)
            }
            if (fadeP >= 1f) prevBitmap = bmp
            prevExpression = effectiveExpression
            return
        }
        prevExpression = effectiveExpression

        // Badan sticker bawaan (alpha opacity hanya untuk gambarnya).
        bodyPaint.alpha = imageAlpha
        darkPaint.alpha = imageAlpha
        smilePaint.alpha = imageAlpha
        leafPaint.alpha = imageAlpha
        // Pipi aslinya semi-transparan (140); skalakan, jangan ditimpa penuh.
        cheekPaint.alpha = (140 * imageAlpha / 255).coerceIn(0, 255)
        bodyPaint.shader = RadialGradient(
            cx - r * 0.35f, cy - r * 0.4f, r * 1.6f,
            intArrayOf(Color.rgb(94, 214, 196), Color.rgb(15, 118, 110)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, bodyPaint)

        // Daun kecil di atas kepala.
        canvas.save()
        canvas.rotate(-24f, cx + r * 0.18f, cy - r * 0.92f)
        canvas.drawOval(
            RectF(cx - r * 0.05f, cy - r * 1.18f, cx + r * 0.42f, cy - r * 0.78f),
            leafPaint
        )
        canvas.restore()

        // Mata, pipi, senyum.
        val eyeY = cy - r * 0.08f
        val eyeDx = r * 0.34f
        val eyeR = r * 0.085f
        canvas.drawCircle(cx - eyeDx, eyeY, eyeR, darkPaint)
        canvas.drawCircle(cx + eyeDx, eyeY, eyeR, darkPaint)
        canvas.drawCircle(cx - r * 0.52f, cy + r * 0.22f, r * 0.14f, cheekPaint)
        canvas.drawCircle(cx + r * 0.52f, cy + r * 0.22f, r * 0.14f, cheekPaint)
        smilePaint.strokeWidth = r * 0.07f
        canvas.drawArc(
            RectF(cx - r * 0.30f, cy + r * 0.02f, cx + r * 0.30f, cy + r * 0.52f),
            25f, 130f, false, smilePaint
        )
    }
}
