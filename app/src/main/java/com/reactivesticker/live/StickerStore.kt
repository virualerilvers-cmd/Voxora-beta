package com.reactivesticker.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/**
 * Penyimpanan gambar sticker pilihan pengguna.
 *
 * Gambar disalin ke penyimpanan internal aplikasi (diperkecil maksimal
 * 1024 px, transparansi dipertahankan) agar tidak bergantung pada izin
 * URI galeri yang bisa hilang. Tanpa gambar pilihan, sticker bawaan
 * prosedural yang dipakai.
 */
object StickerStore {
    private const val FILE_NAME = "sticker.png"
    private const val MAX_PX = 1024

    private fun file(c: Context) = File(c.filesDir, FILE_NAME)

    fun hasCustom(c: Context): Boolean = file(c).exists()

    /** Salin PNG dari [uri]; mengembalikan pesan hasil untuk pengguna. */
    fun saveFromUri(c: Context, uri: Uri): String {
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

        return try {
            FileOutputStream(file(c)).use { out ->
                scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            "Sticker PNG tersimpan (${scaled.width}×${scaled.height})."
        } catch (e: Exception) {
            "Gagal menyimpan sticker: ${e.message}"
        }
    }

    fun loadBitmap(c: Context): Bitmap? {
        val f = file(c)
        if (!f.exists()) return null
        return try {
            BitmapFactory.decodeFile(f.absolutePath)
        } catch (e: Exception) {
            null
        }
    }

    fun clear(c: Context) {
        try { file(c).delete() } catch (_: Exception) {}
    }
}
