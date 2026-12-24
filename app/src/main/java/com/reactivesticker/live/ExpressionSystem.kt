package com.reactivesticker.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.random.Random

/**
 * Ekspresi avatar (21): 3 dasar, sisanya per kategori.
 * [manual] = bisa dipilih lewat Manual Expression Control.
 * [camera] = bisa dideteksi kamera dari kombinasi blendshape
 * MediaPipe (lihat ExpressionAnalysisEngine). Ekspresi lain
 * sengaja manual saja karena indikator blendshape-nya tidak
 * cukup kuat/unik (Stunned, Excited, Smug, Shy, Embarrassed,
 * Pout, Crying, Bored, Tired, Dizzy); tidak dibuat deteksi palsu.
 */
enum class Expression(
    val fileName: String, val label: String,
    val manual: Boolean, val category: String, val camera: Boolean
) {
    IDLE("idle.png", "Idle 1", false, "Dasar", false),
    IDLE2("idle2.png", "Idle 2", false, "Dasar", false),
    IDLE3("idle3.png", "Idle 3", false, "Dasar", false),
    IDLE4("idle4.png", "Idle 4", false, "Dasar", false),
    IDLE5("idle5.png", "Idle 5", false, "Dasar", false),
    IDLE6("idle6.png", "Idle 6", false, "Dasar", false),
    IDLE7("idle7.png", "Idle 7", false, "Dasar", false),
    IDLE8("idle8.png", "Idle 8", false, "Dasar", false),
    SPEAKING("speaking.png", "Speaking", false, "Dasar", false),
    BLINK("blink.png", "Blink", false, "Dasar", true),
    HAPPY("happy.png", "Happy", true, "Positif", true),
    EXCITED("excited.png", "Excited", true, "Positif", false),
    LAUGHING("laughing.png", "Laughing", true, "Positif", true),
    SMUG("smug.png", "Smug", true, "Positif", false),
    SURPRISED("surprised.png", "Surprised", true, "Terkejut", true),
    SHOCKED("shocked.png", "Shocked", true, "Terkejut", true),
    STUNNED("stunned.png", "Stunned", true, "Terkejut", false),
    SAD("sad.png", "Sad", true, "Negatif", true),
    CRYING("crying.png", "Crying", true, "Negatif", false),
    ANGRY("angry.png", "Angry", true, "Negatif", true),
    POUT("pout.png", "Pout", true, "Negatif", false),
    SHY("shy.png", "Shy", true, "Sosial", false),
    EMBARRASSED("embarrassed.png", "Embarrassed", true, "Sosial", false),
    CONFUSED("confused.png", "Confused", true, "Sosial", true),
    BORED("bored.png", "Bored", true, "Sosial", false),
    TIRED("tired.png", "Tired", true, "Kondisi", false),
    SLEEPY("sleepy.png", "Sleepy", true, "Kondisi", true),
    DIZZY("dizzy.png", "Dizzy", true, "Kondisi", false);

    /** Label untuk UI, termasuk cara ekspresi ini bisa aktif. */
    val uiLabel: String
        get() = when {
            !manual -> "$label — $category (otomatis)"
            camera -> "$label — $category (kamera + manual)"
            else -> "$label — $category (manual)"
        }

    companion object {
        val manualEntries: List<Expression> = entries.filter { it.manual }
        val automaticEntries: List<Expression> = entries.filter { !it.manual }
        val cameraEntries: List<Expression> = entries.filter { it.camera }
        fun fromName(name: String?): Expression? =
            entries.firstOrNull { it.name == name }

        /**
         * Rantai fallback bila PNG ekspresi belum diimpor: ekspresi
         * terdekat yang masuk akal, lalu Idle. Avatar tidak hilang
         * dan tidak bergeser hanya karena satu aset belum ada.
         */
        fun fallbackChain(expression: Expression): List<Expression> =
            when (expression) {
                LAUGHING -> listOf(LAUGHING, HAPPY, EXCITED, IDLE)
                HAPPY -> listOf(HAPPY, EXCITED, IDLE)
                EXCITED -> listOf(EXCITED, HAPPY, IDLE)
                SHOCKED -> listOf(SHOCKED, SURPRISED, STUNNED, IDLE)
                SURPRISED -> listOf(SURPRISED, SHOCKED, IDLE)
                STUNNED -> listOf(STUNNED, SURPRISED, DIZZY, IDLE)
                CRYING -> listOf(CRYING, SAD, IDLE)
                SAD -> listOf(SAD, CRYING, IDLE)
                EMBARRASSED -> listOf(EMBARRASSED, SHY, IDLE)
                SHY -> listOf(SHY, EMBARRASSED, IDLE)
                SLEEPY -> listOf(SLEEPY, TIRED, BLINK, IDLE)
                TIRED -> listOf(TIRED, SLEEPY, IDLE)
                BORED -> listOf(BORED, TIRED, IDLE)
                CONFUSED -> listOf(CONFUSED, SURPRISED, IDLE)
                else -> listOf(expression, IDLE)
            }.distinct()
    }
}

/**
 * Pengelola kondisi ekspresi Hybrid, terpisah penuh dari VoiceDetector.
 * VoiceDetector hanya memberi tahu "sedang bicara atau tidak".
 *
 * Urutan prioritas (Multimodal: Camera + Voice + Manual):
 * 1. Manual Expression Override (tetap tampil walau suara terdeteksi;
 *    opacity tetap bereaksi normal karena sistem terpisah)
 * 2. Speaking (VoiceDetector lama)
 * 3. Camera Expression (Happy/Blink dari CameraExpressionDetector)
 * 4. Automatic Blink (hanya Auto Mode saat Idle)
 * 5. Idle
 *
 * Manual membatalkan Blink. Saat Manual Override berakhir, Blink
 * tidak langsung dimulai: jadwal kedipan berikutnya dihitung dari
 * saat override berakhir. Speaking juga membatalkan Blink.
 */
class ExpressionStateManager(
    private val random: Random = Random.Default
) {
    var current: Expression = Expression.IDLE
        private set

    private var nextBlinkAtMs: Long = -1L
    private var blinkEndsAtMs: Long = -1L
    private var wasManual: Boolean = false

    companion object {
        const val BLINK_DURATION_MS = 140L
        const val BLINK_MIN_INTERVAL_MS = 2400L
        const val BLINK_MAX_INTERVAL_MS = 5500L
    }

    private fun scheduleNextBlink(nowMs: Long) {
        val span = BLINK_MAX_INTERVAL_MS - BLINK_MIN_INTERVAL_MS
        nextBlinkAtMs = nowMs + BLINK_MIN_INTERVAL_MS +
            (random.nextDouble() * span).toLong()
    }

    /**
     * @param speaking hasil VoiceDetector (sudah termasuk hold delay)
     * @param manualExpression ekspresi override aktif, null = Auto Mode
     * @param hasManualAsset aset manual tersedia; tanpa aset override
     *        dianggap tidak ada (fallback aman, karakter tidak hilang)
     * @param cameraExpression hasil kamera terbaru (HAPPY/BLINK/null)
     * @param hasCameraAsset aset ekspresi kamera tersedia
     * @param autoBlinkEnabled pengaturan pengguna
     * @param hasBlinkAsset blink.png tersedia
     */
    fun update(
        nowMs: Long,
        speaking: Boolean,
        manualExpression: Expression?,
        hasManualAsset: Boolean,
        cameraExpression: Expression?,
        hasCameraAsset: Boolean,
        autoBlinkEnabled: Boolean,
        hasBlinkAsset: Boolean
    ): Expression {
        // 1. Manual Override menang atas segalanya, termasuk Speaking.
        if (manualExpression != null && hasManualAsset) {
            blinkEndsAtMs = -1L
            nextBlinkAtMs = -1L
            wasManual = true
            current = manualExpression
            return current
        }
        if (wasManual) {
            // Override baru berakhir: jangan Blink langsung, jadwalkan
            // kedipan berikutnya dari sekarang.
            wasManual = false
            blinkEndsAtMs = -1L
            scheduleNextBlink(nowMs)
        }
        // 2. Speaking.
        if (speaking) {
            blinkEndsAtMs = -1L
            nextBlinkAtMs = -1L
            current = Expression.SPEAKING
            return current
        }
        // 3. Camera Expression (sudah di-smoothing/debounce/hold
        //    oleh CameraExpressionDetector).
        if (cameraExpression != null && hasCameraAsset) {
            blinkEndsAtMs = -1L
            nextBlinkAtMs = -1L
            current = cameraExpression
            return current
        }
        // 4. Automatic Blink, hanya Auto Mode saat Idle.
        if (!autoBlinkEnabled || !hasBlinkAsset) {
            blinkEndsAtMs = -1L
            nextBlinkAtMs = -1L
            current = Expression.IDLE
            return current
        }
        if (blinkEndsAtMs > 0L) {
            if (nowMs < blinkEndsAtMs) {
                current = Expression.BLINK
                return current
            }
            blinkEndsAtMs = -1L
            scheduleNextBlink(nowMs)
            current = Expression.IDLE
            return current
        }
        if (nextBlinkAtMs < 0L) scheduleNextBlink(nowMs)
        if (nowMs >= nextBlinkAtMs) {
            blinkEndsAtMs = nowMs + BLINK_DURATION_MS
            current = Expression.BLINK
            return current
        }
        // 5. Idle.
        current = Expression.IDLE
        return current
    }
}

/** Nama arsitektur Multimodal untuk resolver prioritas di atas. */
typealias ExpressionPriorityResolver = ExpressionStateManager

/**
 * Penyimpanan aset ekspresi di penyimpanan internal aplikasi:
 * filesDir/expressions/{idle,speaking,blink,happy,...}.png
 *
 * Mekanisme impor sama dengan PNG lama (StickerStore): salin dari
 * system file picker, perkecil maksimal 1024 px, transparansi dan
 * rasio aspek dipertahankan. PNG lama (sticker.png) tidak disentuh;
 * ia menjadi fallback Idle bila idle.png belum ada.
 */
object ExpressionStore {
    private const val DIR_NAME = "expressions"
    private const val MAX_PX = 1024

    private fun dir(c: Context): File =
        File(c.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    fun file(c: Context, expression: Expression): File =
        File(dir(c), expression.fileName)

    fun has(c: Context, expression: Expression): Boolean =
        file(c, expression).exists()

    /** Salin PNG dari [uri] menjadi aset [expression]. */
    fun saveFromUri(c: Context, expression: Expression, uri: Uri): String {
        val type = c.contentResolver.getType(uri)
        if (type != null && type != "image/png") {
            return "File itu bukan PNG ($type). Pilih gambar PNG transparan."
        }
        val bytes = try {
            c.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } ?: return "Gagal membaca file gambar."

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return "File itu tidak bisa dibaca sebagai gambar."
        }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_PX ||
            bounds.outHeight / (sample * 2) >= MAX_PX
        ) {
            sample *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return "Gagal memuat gambar."

        val scaled = if (bitmap.width > MAX_PX || bitmap.height > MAX_PX) {
            val ratio = MAX_PX.toFloat() / maxOf(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else bitmap

        // Normalisasi kanvas: semua ekspresi disimpan pada kanvas
        // persegi yang sama (sisi = dimensi terbesar, maks 1024),
        // gambar di tengah tanpa diregangkan, alpha dipertahankan.
        // Ini menjaga ukuran/posisi avatar konsisten antar ekspresi;
        // posisi wajah di dalam gambar tetap tanggung jawab aset
        // pengguna (pakai kanvas dan posisi wajah yang sama).
        val side = maxOf(scaled.width, scaled.height)
        val canvasBitmap = if (scaled.width == scaled.height) scaled else {
            Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { bmp ->
                Canvas(bmp).drawBitmap(
                    scaled,
                    (side - scaled.width) / 2f,
                    (side - scaled.height) / 2f,
                    null
                )
            }
        }

        return try {
            FileOutputStream(file(c, expression)).use { out ->
                canvasBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            "${expression.label} PNG tersimpan " +
                "(kanvas ${canvasBitmap.width}×${canvasBitmap.height})."
        } catch (e: Exception) {
            "Gagal menyimpan ${expression.label}: ${e.message}"
        }
    }

    fun loadBitmap(c: Context, expression: Expression): Bitmap? {
        val f = file(c, expression)
        if (!f.exists()) return null
        return try {
            BitmapFactory.decodeFile(f.absolutePath)
        } catch (e: Exception) {
            null
        }
    }

    fun remove(c: Context, expression: Expression) {
        try { file(c, expression).delete() } catch (_: Exception) {}
    }
}
