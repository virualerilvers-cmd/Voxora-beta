package com.reactivesticker.live

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Kunci suara ke satu sticker: rekam sampai 3 contoh suara pendek
 * (mis. "HAH!"), sidik jarinya disimpan lokal per ekspresi.
 */
class SoundLockActivity : Activity() {
    private lateinit var target: Expression
    private lateinit var status: TextView
    @Volatile private var recording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = Expression.fromName(
            intent.getStringExtra("target_expression")
        ) ?: Expression.SHOCKED
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
            setBackgroundColor(Color.rgb(16, 20, 24))
        }
        root.addView(TextView(this).apply {
            text = "Kunci suara ke sticker ${target.label}"
            textSize = 24f
            setTextColor(Color.WHITE)
        })
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(190, 200, 210))
            setPadding(0, 24, 0, 24)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "Rekam contoh suara (1,5 detik)"
            setOnClickListener { recordSample() }
        })
        root.addView(Button(this).apply {
            text = "Hapus kunci suara ${target.label}"
            setOnClickListener {
                SoundLock.clear(this@SoundLockActivity, target)
                refresh()
                Toast.makeText(
                    this@SoundLockActivity,
                    "Kunci suara dihapus", Toast.LENGTH_SHORT
                ).show()
            }
        })
        root.addView(Button(this).apply {
            text = "Selesai"
            setOnClickListener { finish() }
        })
        root.gravity = Gravity.TOP
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        val n = SoundLock.samples(this, target).size
        status.text = "Contoh tersimpan: $n/3.\n\n" +
            "Tap Rekam, lalu langsung buat suara khasmu " +
            "(mis. \"HAH!\") dekat mikrofon. Rekam 3 kali dengan " +
            "suara yang sama biar pengenalannya kuat. " +
            "Pas LIVE, suara itu memunculkan sticker " +
            "${target.label}."
    }

    @SuppressLint("MissingPermission")
    private fun recordSample() {
        if (recording) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO), 7
            )
            return
        }
        recording = true
        status.text = "Merekam… buat suaramu sekarang!"
        thread {
            val sampleRate = 16000
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 8192))
                .build()
            val frames = mutableListOf<FloatArray>()
            try {
                rec.startRecording()
                val buffer = ShortArray(512)
                val deadline = System.currentTimeMillis() + 1500L
                while (System.currentTimeMillis() < deadline) {
                    val read = rec.read(buffer, 0, 512)
                    if (read <= 0) continue
                    val samples = FloatArray(512)
                    var sumSq = 0.0
                    for (i in 0 until minOf(read, 512)) {
                        samples[i] = buffer[i] / 32768f
                        sumSq += samples[i].toDouble() * samples[i]
                    }
                    val rms = sqrt(sumSq / 512)
                    if (rms > 0.01) {
                        frames += SoundLock.bandEnergies(
                            SoundLock.fftMags(samples)
                        )
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
            val emb = SoundLock.embedding(frames)
            runOnUiThread {
                recording = false
                if (emb == null) {
                    status.text = "Suara terlalu pelan/pendek, " +
                        "coba lagi lebih keras."
                } else {
                    SoundLock.addSample(this, target, emb)
                    refresh()
                    Toast.makeText(
                        this, "Contoh suara ${target.label} terkunci",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }
}
