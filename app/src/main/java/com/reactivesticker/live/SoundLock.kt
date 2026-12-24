package com.reactivesticker.live

import android.content.Context
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Lock Suara: sidik jari pola suara pendek per sticker.
 * Embedding = rata-rata log-energi 24 pita frekuensi (mirip mel)
 * selama segmen suara, dinormalisasi. Disimpan lokal sebagai angka.
 */
object SoundLock {
    const val BANDS = 24
    private const val PREF = "sound_lock"

    /** Pita log dari 100 Hz sampai 7000 Hz pada FFT 512 @16kHz. */
    fun bandEnergies(mags: FloatArray, sampleRate: Int = 16000): FloatArray {
        val out = FloatArray(BANDS)
        val counts = IntArray(BANDS)
        val binHz = sampleRate.toDouble() / (mags.size * 2)
        val lo = ln(100.0)
        val hi = ln(7000.0)
        for (bin in 2 until mags.size) {
            val freq = bin * binHz
            if (freq < 100.0 || freq > 7000.0) continue
            val idx = ((ln(freq) - lo) / (hi - lo) * BANDS)
                .toInt().coerceIn(0, BANDS - 1)
            out[idx] += mags[bin] * mags[bin]
            counts[idx]++
        }
        for (i in 0 until BANDS) {
            val avg = if (counts[i] > 0) out[i] / counts[i] else 0f
            out[i] = ln(avg + 1e-9f)
        }
        return out
    }

    fun embedding(frames: List<FloatArray>): FloatArray? {
        if (frames.size < 4) return null
        val mean = FloatArray(BANDS)
        for (f in frames) for (i in 0 until BANDS) mean[i] += f[i]
        for (i in 0 until BANDS) mean[i] /= frames.size
        val center = mean.average().toFloat()
        var norm = 0f
        for (i in 0 until BANDS) {
            mean[i] -= center
            norm += mean[i] * mean[i]
        }
        norm = sqrt(norm)
        if (norm < 1e-6f) return null
        for (i in 0 until BANDS) mean[i] /= norm
        return mean
    }

    fun similarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in 0 until minOf(a.size, b.size)) dot += a[i] * b[i]
        return dot
    }

    fun samples(c: Context, expr: Expression): List<FloatArray> {
        val raw = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(expr.name, null) ?: return emptyList()
        return raw.split(";").filter { it.isNotBlank() }.map { part ->
            part.split(",").map { it.toFloat() }.toFloatArray()
        }
    }

    fun addSample(c: Context, expr: Expression, emb: FloatArray) {
        val list = samples(c, expr).toMutableList()
        list += emb
        while (list.size > 3) list.removeAt(0)
        save(c, expr, list)
    }

    fun clear(c: Context, expr: Expression) = save(c, expr, emptyList())

    private fun save(c: Context, expr: Expression, list: List<FloatArray>) {
        val raw = list.joinToString(";") { emb ->
            emb.joinToString(",") { "%.4f".format(it) }
        }
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(expr.name, raw).apply()
    }

    fun allLocked(c: Context): Map<Expression, List<FloatArray>> =
        Expression.entries.mapNotNull { expr ->
            val s = samples(c, expr)
            if (s.isEmpty()) null else expr to s
        }.toMap()

    /** FFT radix-2 sederhana untuk rekaman contoh. */
    fun fftMags(samples: FloatArray): FloatArray {
        val n = samples.size
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until n) {
            val w = 0.5 - 0.5 * cos(2 * Math.PI * i / (n - 1))
            re[i] = samples[i] * w
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * Math.PI / len
            val wr = cos(ang); val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0; var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr -
                        im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi +
                        im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val nwr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr; cwr = nwr
                }
                i += len
            }
            len = len shl 1
        }
        return FloatArray(n / 2) { bin ->
            sqrt(re[bin] * re[bin] + im[bin] * im[bin]).toFloat()
        }
    }
}
