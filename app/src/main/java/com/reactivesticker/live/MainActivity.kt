package com.reactivesticker.live

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/**
 * Voxora UI/UX Redesign 2.0 — Modern Companion Dashboard.
 *
 * Bottom navigation empat halaman (Home, Avatar, Detection,
 * Settings) dibangun sekali lalu ditampilkan/disembunyikan;
 * pindah halaman tidak memulai ulang OverlayService dan tidak
 * membuat proses kamera/mikrofon baru. Tanpa framework UI baru:
 * View Android native yang sama, dark clean, cards sederhana,
 * section lanjutan expandable. Semua fungsi lama dipertahankan.
 */
class MainActivity : Activity() {

    // Palet dark clean, accent terbatas.
    private val bg = Color.rgb(15, 18, 24)
    private val surface = Color.rgb(26, 31, 39)
    private val surfaceAlt = Color.rgb(33, 40, 51)
    private val textMain = Color.rgb(242, 244, 248)
    private val textMuted = Color.rgb(154, 164, 178)
    private val accent = Color.rgb(45, 212, 191)
    private val danger = Color.rgb(248, 113, 113)

    private var currentTab = 0
    private val pages = mutableListOf<View>()
    private val navButtons = mutableListOf<TextView>()

    private lateinit var homeStatusText: TextView
    private lateinit var homePreview: ImageView
    private lateinit var homeExpressionText: TextView
    private lateinit var statusText: TextView
    private lateinit var meterText: TextView
    private lateinit var meterBar: ProgressBar
    private lateinit var previewImage: ImageView
    private lateinit var stickerStatus: TextView
    private val expressionPreviews = HashMap<Expression, ImageView>()
    private val expressionStatuses = HashMap<Expression, TextView>()
    private val expressionImportButtons = HashMap<Expression, Button>()
    private val expressionRemoveButtons = HashMap<Expression, Button>()
    private lateinit var manualModeText: TextView
    private lateinit var manualPreview: ImageView
    private lateinit var manualStatus: TextView
    private lateinit var manualImportButton: Button
    private lateinit var manualRemoveButton: Button
    private lateinit var manualLockButton: Button
    private var selectedManual: Expression = Expression.EXCITED
    private var selectedDurationSec: Int = 5
    private lateinit var cameraStatusText: TextView
    private lateinit var debugText: TextView
    private lateinit var calibrationText: TextView
    private lateinit var audioDebugText: TextView
    private lateinit var micCalibrationText: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val poller = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Settings.migrateRemoveGlow(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        fun rounded(color: Int, radiusDp: Int = 16, stroke: Int? = null) =
            GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(radiusDp).toFloat()
                if (stroke != null) setStroke(dp(1), stroke)
            }

        fun pageTitle(text: String, subtitle: String) =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    this.text = text
                    textSize = 26f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(textMain)
                })
                addView(TextView(this@MainActivity).apply {
                    this.text = subtitle
                    textSize = 14f
                    setTextColor(textMuted)
                    setPadding(0, dp(2), 0, dp(14))
                })
            }

        fun card(title: String? = null): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surface)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
                if (title != null) {
                    addView(TextView(this@MainActivity).apply {
                        text = title
                        textSize = 16f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(textMain)
                        setPadding(0, 0, 0, dp(8))
                    })
                }
            }

        fun body(text: String, muted: Boolean = true) = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(if (muted) textMuted else textMain)
            setLineSpacing(0f, 1.15f)
        }

        fun button(
            text: String, primary: Boolean = false, action: () -> Unit
        ) = Button(this).apply {
            this.text = text
            textSize = 14f
            isAllCaps = false
            setTextColor(if (primary) Color.rgb(8, 32, 29) else textMain)
            background = rounded(
                if (primary) accent else surfaceAlt, 12,
                if (primary) null else Color.rgb(52, 62, 78)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(8) }
            setOnClickListener { action() }
        }

        fun checkBox(text: String, checked: Boolean, onChange: (Boolean) -> Unit) =
            CheckBox(this).apply {
                this.text = text
                textSize = 14f
                setTextColor(textMain)
                buttonTintList = ColorStateList.valueOf(accent)
                isChecked = checked
                setPadding(0, dp(6), 0, dp(6))
                setOnCheckedChangeListener { _, c -> onChange(c) }
            }

        fun sliderInto(
            parent: LinearLayout, label: String, min: Int, max: Int,
            value: Int, unit: String, onChange: (Int) -> Unit
        ) {
            val labelView = body("", muted = false).apply {
                setPadding(0, dp(10), 0, 0)
            }
            fun render(v: Int) { labelView.text = "$label: $v$unit" }
            render(value)
            parent.addView(labelView)
            parent.addView(SeekBar(this).apply {
                this.max = max - min
                progress = value - min
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: SeekBar?, p: Int, fromUser: Boolean
                    ) {
                        val v = p + min
                        render(v)
                        if (fromUser) onChange(v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) { pushSettings() }
                })
            })
        }

        fun spinnerInto(
            parent: LinearLayout, labels: List<String>, selected: Int,
            onSelect: (Int) -> Unit
        ) {
            val adapter = object : ArrayAdapter<String>(
                this, android.R.layout.simple_spinner_item, labels
            ) {
                override fun getView(
                    position: Int, convertView: View?, parent: ViewGroup
                ): View = (super.getView(position, convertView, parent)
                    as TextView).apply {
                    setTextColor(textMain)
                    textSize = 15f
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }

                override fun getDropDownView(
                    position: Int, convertView: View?, parent: ViewGroup
                ): View = (super.getDropDownView(position, convertView, parent)
                    as TextView).apply {
                    setTextColor(textMain)
                    setBackgroundColor(surfaceAlt)
                    textSize = 15f
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }
            }
            parent.addView(Spinner(this).apply {
                this.adapter = adapter
                background = rounded(surfaceAlt, 12, Color.rgb(52, 62, 78))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
                ).apply { topMargin = dp(8) }
                setSelection(selected.coerceIn(0, labels.size - 1))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        parent: AdapterView<*>?, view: View?, pos: Int, id: Long
                    ) = onSelect(pos)
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            })
        }

        /** Section lanjutan yang bisa dibuka/tutup, default tertutup. */
        fun expandable(
            parent: LinearLayout, title: String, build: (LinearLayout) -> Unit
        ) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val header = TextView(this).apply {
                text = "▸  $title"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(accent)
                setPadding(0, dp(12), 0, dp(4))
                setOnClickListener {
                    val open = container.visibility != View.VISIBLE
                    container.visibility = if (open) View.VISIBLE else View.GONE
                    text = "${if (open) "▾" else "▸"}  $title"
                }
            }
            parent.addView(header)
            parent.addView(container)
            build(container)
        }

        fun page(build: (LinearLayout) -> Unit): ScrollView {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(20), dp(18), dp(20))
            }
            build(content)
            return ScrollView(this).apply {
                setBackgroundColor(bg)
                isFillViewport = true
                addView(content)
                visibility = View.GONE
            }
        }

        // ---------- HOME ----------
        val homePage = page { root ->
            root.addView(pageTitle("Voxora", "Avatar Companion"))
            val previewCard = card()
            homePreview = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(168), dp(168))
                    .apply { gravity = Gravity.CENTER_HORIZONTAL }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            previewCard.addView(homePreview)
            homeExpressionText = body("", muted = false).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            }
            previewCard.addView(homeExpressionText)
            root.addView(previewCard)

            val controlCard = card("Kontrol")
            controlCard.addView(button("Mulai Setup Mode", primary = true) {
                startMode(live = false)
            })
            controlCard.addView(button("Kunci — LIVE Mode", primary = true) {
                startMode(live = true)
            })
            controlCard.addView(button("Berhentikan Voxora") {
                startService(Intent(this, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_STOP))
            })
            controlCard.addView(body(
                "Setup: avatar bisa digeser. LIVE: posisi terkunci, " +
                    "sentuhan tembus ke aplikasi di bawahnya."
            ).apply { setPadding(0, dp(8), 0, 0) })
            root.addView(controlCard)

            val statusCard = card("Status sistem")
            homeStatusText = body("")
            statusCard.addView(homeStatusText)
            statusText = body("")
            statusCard.addView(statusText)
            expandable(statusCard, "Izin") { box ->
                box.addView(button("Izinkan tampil di atas aplikasi lain") {
                    requestOverlay()
                })
                box.addView(button("Izinkan mikrofon dan notifikasi") {
                    requestMic()
                })
                box.addView(button("Izinkan kamera (opsional)") {
                    requestCamera()
                })
            }
            root.addView(statusCard)
        }

        // ---------- AVATAR ----------
        val avatarPage = page { root ->
            root.addView(pageTitle("Avatar", "Ekspresi PNG dan override manual"))
            val basicCard = card("Ekspresi dasar")
            basicCard.addView(body(
                "Idle, Speaking, Blink. PNG transparan, kanvas persegi " +
                    "yang sama dan posisi wajah konsisten agar avatar " +
                    "tidak bergeser. Aset belum ada memakai fallback."
            ))
            for (expr in Expression.automaticEntries) {
                basicCard.addView(body(
                    "${expr.label} (${expr.fileName})", muted = false
                ).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, dp(14), 0, 0)
                })
                val preview = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
                        .apply { topMargin = dp(4) }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                expressionPreviews[expr] = preview
                basicCard.addView(preview)
                val status = body("")
                expressionStatuses[expr] = status
                basicCard.addView(status)
                val importBtn = button("Import ${expr.label} PNG") {
                    pickExpression(expr)
                }
                expressionImportButtons[expr] = importBtn
                basicCard.addView(importBtn)
                val removeBtn = button("Remove ${expr.label} PNG") {
                    ExpressionStore.remove(this, expr)
                    refreshExpressions()
                    pushSettings()
                    Toast.makeText(
                        this, "${expr.label} PNG dihapus", Toast.LENGTH_SHORT
                    ).show()
                }
                expressionRemoveButtons[expr] = removeBtn
                basicCard.addView(removeBtn)
                basicCard.addView(button(
                    "Kunci wajah ke sticker ${expr.label}"
                ) { lockFaceTo(expr) })
                basicCard.addView(button(
                    "Kunci suara ke sticker ${expr.label}"
                ) { lockSoundTo(expr) })
            }
            basicCard.addView(checkBox(
                "Auto Blink (kedipan saat Idle, perlu Blink PNG)",
                Settings.autoBlinkEnabled(this)
            ) { checked ->
                Settings.save(this, autoBlinkEnabled = checked)
                pushSettings()
            })
            expandable(basicCard, "PNG sticker lama (fallback Idle)") { box ->
                previewImage = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
                        .apply { topMargin = dp(8) }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                box.addView(previewImage)
                stickerStatus = body("")
                box.addView(stickerStatus)
                box.addView(button("Pilih PNG transparan dari galeri") { pickPng() })
                box.addView(button("Kembali ke sticker bawaan") {
                    StickerStore.clear(this)
                    refreshStickerPreview()
                    pushSettings()
                    Toast.makeText(
                        this, "Sticker bawaan dipakai lagi", Toast.LENGTH_SHORT
                    ).show()
                })
            }
            root.addView(basicCard)

            val manualCard = card("Manual Expression")
            manualModeText = body("Mode: Auto", muted = false)
            manualCard.addView(manualModeText)
            manualCard.addView(body(
                "Override menang atas Speaking, kamera, dan Blink; " +
                    "opacity tetap bereaksi terhadap suara. Berakhir " +
                    "kembali ke kondisi suara/kamera terbaru. Bekerja " +
                    "tanpa kamera; restart aplikasi kembali Auto."
            ))
            val manualLabels = Expression.manualEntries.map { it.uiLabel }
            selectedManual = Expression.fromName(Settings.lastManualExpression(this))
                ?.takeIf { it.manual } ?: Expression.EXCITED
            spinnerInto(
                manualCard, manualLabels,
                Expression.manualEntries.indexOf(selectedManual)
            ) { pos ->
                selectedManual = Expression.manualEntries[pos]
                refreshManualPanel()
            }
            manualPreview = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
                    .apply { topMargin = dp(8) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            manualCard.addView(manualPreview)
            manualStatus = body("")
            manualCard.addView(manualStatus)
            manualImportButton = button("Import Manual PNG") {
                pickExpression(selectedManual)
            }
            manualCard.addView(manualImportButton)
            manualRemoveButton = button("Remove Manual PNG") {
                ExpressionStore.remove(this, selectedManual)
                if (AppState.manualExpressionName == selectedManual.name) {
                    AppState.manualExpressionName = null
                }
                refreshManualPanel()
                pushSettings()
            }
            manualCard.addView(manualRemoveButton)
            manualLockButton = button("Kunci wajah ke sticker ini") {
                lockFaceTo(selectedManual)
            }
            manualCard.addView(manualLockButton)
            manualCard.addView(button(
                "Kunci suara ke sticker manual ini"
            ) { lockSoundTo(selectedManual) })
            val durationLabels = listOf(
                "Temporary 5 Seconds", "Temporary 15 Seconds", "Until Changed"
            )
            val durationValues = listOf(5, 15, 0)
            selectedDurationSec = Settings.manualDurationSec(this)
            spinnerInto(
                manualCard, durationLabels,
                durationValues.indexOf(selectedDurationSec)
            ) { pos ->
                selectedDurationSec = durationValues[pos]
                Settings.save(this, manualDurationSec = selectedDurationSec)
            }
            manualCard.addView(button("Terapkan Manual Expression", primary = true) {
                applyManual(selectedDurationSec)
            })
            manualCard.addView(button("Preview 5 detik di overlay") {
                applyManual(5)
            })
            manualCard.addView(button("Auto Mode") {
                AppState.manualExpressionName = null
                AppState.manualUntilElapsedMs = 0L
                pushSettings()
                Toast.makeText(this, "Auto Mode aktif", Toast.LENGTH_SHORT).show()
            })
            root.addView(manualCard)
        }

        // ---------- DETECTION ----------
        val detectionPage = page { root ->
            root.addView(pageTitle("Detection", "Kamera dan suara, diproses lokal"))
            val cameraCard = card("Camera Detection")
            cameraCard.addView(body(
                "MediaPipe Face Landmarker: Happy, Laughing, Surprised, " +
                    "Shocked, Angry, Sad, Confused (eksperimental), " +
                    "Blink, Sleepy dari kombinasi blendshape. Bukan " +
                    "pembaca emosi pasti; frame tidak disimpan/diunggah. " +
                    "Bila TikTok memakai kamera, Voice + Manual tetap jalan."
            ))
            cameraCard.addView(checkBox(
                "Camera Detection Enable", Settings.cameraEnabled(this)
            ) { checked ->
                Settings.save(this, cameraEnabled = checked)
                if (checked && !cameraGranted()) requestCamera()
                pushSettings()
            })
            cameraStatusText = body("")
            cameraCard.addView(cameraStatusText)
            sliderInto(
                cameraCard, "Camera Sensitivity", 0, 100,
                Settings.cameraSensitivity(this), ""
            ) { Settings.save(this, cameraSensitivity = it); pushSettings() }
            sliderInto(
                cameraCard, "Expression Hold Duration", 0, 5000,
                Settings.expressionHoldMs(this), " ms"
            ) { Settings.save(this, expressionHoldMs = it); pushSettings() }
            sliderInto(
                cameraCard, "Target FPS analisis", 10, 60,
                Settings.cameraTargetFps(this), " fps"
            ) { Settings.save(this, cameraTargetFps = it); pushSettings() }
            sliderInto(
                cameraCard, "Smoothing ekspresi (0 responsif, 100 halus)",
                0, 100, Settings.cameraSmoothing(this), ""
            ) { Settings.save(this, cameraSmoothing = it); pushSettings() }
            cameraCard.addView(body(
                "Resolusi analisis (lebih tinggi = wajah jauh lebih " +
                    "mudah, lebih berat):"
            ).apply { setPadding(0, dp(10), 0, 0) })
            val resolutions = listOf("640x480", "1280x720", "1920x1080")
            spinnerInto(
                cameraCard, resolutions,
                resolutions.indexOf(Settings.cameraResolution(this))
            ) { pos ->
                if (resolutions[pos] != Settings.cameraResolution(this)) {
                    Settings.save(this, cameraResolution = resolutions[pos])
                    pushSettings()
                }
            }
            cameraCard.addView(body(
                "Delegate (Otomatis = GPU, gagal otomatis CPU):"
            ).apply { setPadding(0, dp(10), 0, 0) })
            val delegates = listOf("Otomatis", "CPU saja")
            spinnerInto(
                cameraCard, delegates,
                delegates.indexOf(Settings.cameraDelegateMode(this))
            ) { pos ->
                if (delegates[pos] != Settings.cameraDelegateMode(this)) {
                    Settings.save(this, cameraDelegateMode = delegates[pos])
                    pushSettings()
                }
            }
            calibrationText = body("")
            cameraCard.addView(calibrationText)
            cameraCard.addView(button(
                "Kalibrasi wajah netral (~1 detik, ekspresi biasa)"
            ) { calibrateNeutral() })
            cameraCard.addView(button("Batalkan kalibrasi") {
                AppState.calibrationRequested = false
                AppState.calibrationStatus = "Kalibrasi dibatalkan."
            })
            cameraCard.addView(button("Hapus kalibrasi wajah netral") {
                Settings.clearBlendshapeBaseline(this)
                AppState.calibrationStatus = "Kalibrasi dihapus."
                pushSettings()
                Toast.makeText(this, "Kalibrasi dihapus", Toast.LENGTH_SHORT)
                    .show()
            })
            cameraCard.addView(button(
                "Pindai Wajah satu sticker (ala Face ID)"
            ) {
                val labels = Expression.entries.map {
                    it.label
                }.toTypedArray()
                android.app.AlertDialog.Builder(this)
                    .setTitle("Pilih satu sticker untuk dipindai")
                    .setItems(labels) { _, which ->
                        lockFaceTo(Expression.entries[which])
                    }
                    .show()
            })
            cameraCard.addView(button("Prototype Diagnosis Kamera (A/B)") {
                startActivity(
                    android.content.Intent(
                        this, CameraDiagnosticActivity::class.java
                    )
                )
            })
            expandable(cameraCard, "Expression Test Mode") { box ->
                box.addView(checkBox(
                    "Tampilkan Expression Test Mode",
                    Settings.debugEnabled(this)
                ) { checked ->
                    Settings.save(this, debugEnabled = checked)
                    refreshStatus()
                })
                debugText = body("")
                box.addView(debugText)
            }
            root.addView(cameraCard)

            val voiceCard = card("Voice Detection")
            voiceCard.addView(body(
                "VAD lokal kombinasi fitur, bukan hanya volume. Preset " +
                    "Gaming / Streaming paling ketat menolak musik/game " +
                    "dari speaker HP sambil tetap peka suara pelan. " +
                    "Audio tidak direkam/disimpan."
            ))
            val presetNames = listOf(
                "Quiet Room", "Normal", "Noisy Room", "Gaming / Streaming"
            )
            spinnerInto(
                voiceCard, presetNames,
                presetNames.indexOf(Settings.voicePreset(this))
            ) { pos ->
                val preset = presetNames[pos]
                if (preset != Settings.voicePreset(this)) {
                    applyVoicePreset(preset)
                }
            }
            sliderInto(
                voiceCard, "Detection Sensitivity", 0, 100,
                Settings.sensitivity(this), ""
            ) { Settings.save(this, sensitivity = it); pushSettings() }
            sliderInto(
                voiceCard, "Noise Rejection", 0, 100,
                Settings.noiseRejection(this), ""
            ) { Settings.save(this, noiseRejection = it); pushSettings() }
            sliderInto(
                voiceCard, "Speech Hold", 0, 1500,
                Settings.speechHoldMs(this), " ms"
            ) { Settings.save(this, speechHoldMs = it); pushSettings() }
            sliderInto(
                voiceCard, "Release Delay", 0, 2000,
                Settings.holdMs(this), " ms"
            ) { Settings.save(this, holdMs = it); pushSettings() }
            voiceCard.addView(checkBox(
                "Automatic Gain Control (berlaku saat overlay dimulai ulang)",
                Settings.agcEnabled(this)
            ) { checked ->
                Settings.save(this, agcEnabled = checked)
                pushSettings()
            })
            micCalibrationText = body("")
            voiceCard.addView(micCalibrationText)
            voiceCard.addView(button(
                "Microphone Calibration (ruangan tenang ~2 detik)"
            ) {
                if (!AppState.running) {
                    Toast.makeText(
                        this, "Mulai Setup Mode dulu agar mikrofon berjalan",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    AppState.micCalibrationRequested = true
                    AppState.micCalibrationStatus =
                        "Kalibrasi mikrofon… tetap tenang."
                }
            })
            voiceCard.addView(button("Reset pengaturan Voice ke default") {
                Settings.save(
                    this, sensitivity = Settings.DEFAULT_SENSITIVITY,
                    holdMs = Settings.DEFAULT_HOLD_MS, noiseRejection = 55,
                    speechHoldMs = 350, voicePreset = "Normal",
                    micCalibrationFloorDb = -90f, agcEnabled = true
                )
                pushSettings()
                Toast.makeText(
                    this, "Voice kembali ke default", Toast.LENGTH_SHORT
                ).show()
                recreate()
            })
            expandable(voiceCard, "Audio Debug Panel & meter") { box ->
                meterBar = ProgressBar(
                    this, null, android.R.attr.progressBarStyleHorizontal
                ).apply {
                    max = 100
                    progressTintList = ColorStateList.valueOf(accent)
                }
                box.addView(meterBar)
                meterText = body("")
                box.addView(meterText)
                audioDebugText = body("")
                box.addView(audioDebugText)
            }
            root.addView(voiceCard)
        }

        // ---------- SETTINGS ----------
        val settingsPage = page { root ->
            root.addView(pageTitle("Settings", "Overlay dan tampilan avatar"))
            val opacityCard = card("Opacity")
            opacityCard.addView(checkBox(
                "Opacity reaktif suara (Idle rendah, Speaking tinggi)",
                Settings.reactiveOpacityEnabled(this)
            ) { checked ->
                Settings.save(this, reactiveOpacityEnabled = checked)
                pushSettings()
            })
            sliderInto(
                opacityCard, "Idle Opacity", 0, 100,
                Settings.idleOpacity(this), "%"
            ) { Settings.save(this, idleOpacity = it); pushSettings() }
            sliderInto(
                opacityCard, "Speaking Opacity", 0, 100,
                Settings.speakingOpacity(this), "%"
            ) { Settings.save(this, speakingOpacity = it); pushSettings() }
            opacityCard.addView(body(
                "Diam di Idle Opacity, bicara naik dan menetap di " +
                    "Speaking Opacity (tidak berayun), berhenti turun " +
                    "kembali. Speaking efektif tidak pernah di bawah Idle."
            ).apply { setPadding(0, dp(8), 0, 0) })
            sliderInto(
                opacityCard, "Transition In (fade-in, 0 = instan)",
                0, 5000, Settings.transitionInMs(this), " ms"
            ) { Settings.save(this, transitionInMs = it); pushSettings() }
            sliderInto(
                opacityCard, "Transition Out (fade-out, 0 = instan)",
                0, 10000, Settings.transitionOutMs(this), " ms"
            ) { Settings.save(this, transitionOutMs = it); pushSettings() }
            sliderInto(
                opacityCard, "Delay sebelum fade-out",
                0, 5000, Settings.fadeOutDelayMs(this), " ms"
            ) { Settings.save(this, fadeOutDelayMs = it); pushSettings() }
            opacityCard.addView(body(
                "Kurva fade (bentuk perubahan opacity):"
            ).apply { setPadding(0, dp(10), 0, 0) })
            val curves = listOf(
                "Eksponensial", "Halus", "Linear",
                "Cepat di awal", "Cepat di akhir"
            )
            spinnerInto(
                opacityCard, curves,
                curves.indexOf(Settings.fadeCurve(this))
            ) { pos ->
                if (curves[pos] != Settings.fadeCurve(this)) {
                    Settings.save(this, fadeCurve = curves[pos])
                    pushSettings()
                }
            }
            sliderInto(
                opacityCard, "Membesar saat Speaking",
                0, 25, Settings.speakingPulsePercent(this), "%"
            ) {
                Settings.save(this, speakingPulsePercent = it)
                pushSettings()
            }
            opacityCard.addView(button(
                "Preview fade (Speaking 2 detik di overlay)"
            ) {
                AppState.opacityPreviewUntilMs =
                    android.os.SystemClock.elapsedRealtime() + 2000L
                pushSettings()
                Toast.makeText(
                    this,
                    "Lihat overlay: naik ke Speaking lalu fade-out",
                    Toast.LENGTH_SHORT
                ).show()
            })
            root.addView(opacityCard)

            val animCard = card("Animasi Sticker")
            animCard.addView(checkBox(
                "Shake saat Idle (bergerak sendiri pas diam)",
                Settings.shakeEnabled(this)
            ) { checked ->
                Settings.save(this, shakeEnabled = checked)
                pushSettings()
            })
            val shakeStyles = listOf("Goyang Napas", "Getar Halus")
            spinnerInto(
                animCard, shakeStyles,
                shakeStyles.indexOf(Settings.shakeStyle(this))
                    .coerceAtLeast(0)
            ) { pos ->
                if (shakeStyles[pos] != Settings.shakeStyle(this)) {
                    Settings.save(this, shakeStyle = shakeStyles[pos])
                    pushSettings()
                }
            }
            sliderInto(
                animCard, "Kekuatan shake", 0, 100,
                Settings.shakeStrength(this), ""
            ) {
                Settings.save(this, shakeStrength = it)
                pushSettings()
            }
            animCard.addView(checkBox(
                "Loncat kecil saat ganti ekspresi (transisi)",
                Settings.jumpEnabled(this)
            ) { checked ->
                Settings.save(this, jumpEnabled = checked)
                pushSettings()
            })
            sliderInto(
                animCard, "Kekuatan loncat", 0, 100,
                Settings.jumpStrength(this), ""
            ) {
                Settings.save(this, jumpStrength = it)
                pushSettings()
            }
            animCard.addView(checkBox(
                "Rotasi Idle 1-8 (bergantian sendiri)",
                Settings.idleRotationEnabled(this)
            ) { checked ->
                Settings.save(this, idleRotationEnabled = checked)
                pushSettings()
            })
            animCard.addView(checkBox(
                "Mikrofon Voxora aktif (matikan agar mic TikTok bunyi)",
                Settings.micEnabled(this)
            ) { checked ->
                Settings.save(this, micEnabled = checked)
                pushSettings()
            })
            animCard.addView(checkBox(
                "Berbagi mikrofon dengan TikTok (mic LIVE tetap bunyi)",
                Settings.shareMicEnabled(this)
            ) { checked ->
                Settings.save(this, shareMicEnabled = checked)
                pushSettings()
                Toast.makeText(
                    this,
                    "Stop lalu nyalakan lagi overlay agar berlaku",
                    Toast.LENGTH_LONG
                ).show()
            })
            animCard.addView(checkBox(
                "Kunci wajah aktif (template Pindai Wajah)",
                Settings.faceLockEnabled(this)
            ) { checked ->
                Settings.save(this, faceLockEnabled = checked)
                pushSettings()
            })
            animCard.addView(checkBox(
                "Kunci suara aktif (suara khas per sticker)",
                Settings.soundLockEnabled(this)
            ) { checked ->
                Settings.save(this, soundLockEnabled = checked)
                pushSettings()
            })
            sliderInto(
                animCard, "Sensitivitas kunci suara", 0, 100,
                Settings.soundLockSensitivity(this), ""
            ) {
                Settings.save(this, soundLockSensitivity = it)
                pushSettings()
            }
            root.addView(animCard)

            val overlayCard = card("Overlay")
            sliderInto(
                overlayCard, "Ukuran avatar", 70, 260,
                Settings.sizeDp(this), " dp"
            ) { Settings.save(this, sizeDp = it); pushSettings() }
            overlayCard.addView(body(
                "Geser avatar di Setup Mode, kunci di LIVE Mode agar " +
                    "sentuhan tembus ke aplikasi di bawahnya."
            ).apply { setPadding(0, dp(8), 0, 0) })
            root.addView(overlayCard)

            val generalCard = card("Umum")
            generalCard.addView(body(
                "Voxora 2.4.0 — Lock Wajah ke Sticker\n" +
                    "MediaPipe 1.5.0 • CameraX 1.6.2 • SDK 36 • " +
                    "21 ekspresi PNG • tanpa Glow"
            ))
            expandable(generalCard, "Cara uji singkat") { box ->
                box.addView(body(
                    "1. Beri izin overlay + mikrofon di Home.\n" +
                        "2. Mulai Setup Mode, buka aplikasi lain: avatar melayang.\n" +
                        "3. Geser avatar, atur ukuran di Settings.\n" +
                        "4. Bicara: opacity naik, ekspresi Speaking. Diam: turun ke Idle.\n" +
                        "5. Musik dari HP ini tidak boleh terus memicu Speaking.\n" +
                        "6. Kunci LIVE Mode: sentuhan tembus.\n" +
                        "7. Uji TikTok LIVE Mobile gaming: pastikan avatar " +
                        "benar-benar terlihat penonton, jangan diasumsikan."
                ))
            }
            root.addView(generalCard)
        }

        pages.addAll(listOf(homePage, avatarPage, detectionPage, settingsPage))

        val contentFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            pages.forEach {
                addView(it, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ))
            }
        }

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(surface)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }
        val navItems = listOf(
            "⌂\nHome", "☺\nAvatar", "◉\nDetection", "⚙\nSettings"
        )
        navItems.forEachIndexed { index, label ->
            val item = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener { showTab(index) }
            }
            navButtons.add(item)
            navBar.addView(item)
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(contentFrame)
            addView(navBar)
        }
        setContentView(shell)
        showTab(0)
    }

    private fun showTab(index: Int) {
        currentTab = index
        pages.forEachIndexed { i, page ->
            page.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        navButtons.forEachIndexed { i, item ->
            item.setTextColor(if (i == index) accent else textMuted)
            item.setTypeface(
                item.typeface,
                if (i == index) Typeface.BOLD else Typeface.NORMAL
            )
        }
        // Preview hanya diperbarui saat halaman dibuka, bukan per frame.
        if (index == 0) refreshHomePreview()
        if (index == 1) refreshExpressions()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStickerPreview()
        refreshExpressions()
        refreshHomePreview()
        handler.post(poller)
    }

    override fun onPause() {
        handler.removeCallbacks(poller)
        super.onPause()
    }

    private fun refreshHomePreview() {
        if (!::homePreview.isInitialized) return
        val bmp = ExpressionStore.loadBitmap(this, Expression.IDLE)
            ?: StickerStore.loadBitmap(this)
        homePreview.setImageBitmap(bmp)
        homeExpressionText.text = if (bmp != null) {
            "Avatar siap"
        } else {
            "Avatar bawaan — import PNG di tab Avatar"
        }
    }

    private fun refreshStickerPreview() {
        if (!::previewImage.isInitialized) return
        val bitmap = StickerStore.loadBitmap(this)
        previewImage.setImageBitmap(bitmap)
        stickerStatus.text = if (bitmap != null) {
            "Memakai PNG pilihanmu (${bitmap.width}×${bitmap.height})."
        } else {
            "Memakai sticker bawaan."
        }
    }

    /** LOCK: tautkan ekspresi wajah asli ke satu sticker. */
    private fun lockFaceTo(expr: Expression) {
        startActivity(
            android.content.Intent(this, FaceScanActivity::class.java)
                .putExtra("target_expression", expr.name)
        )
    }

    /** LOCK SUARA: tautkan suara khas ke satu sticker. */
    private fun lockSoundTo(expr: Expression) {
        startActivity(
            android.content.Intent(this, SoundLockActivity::class.java)
                .putExtra("target_expression", expr.name)
        )
    }

    private fun refreshExpressions() {
        for (expr in Expression.automaticEntries) {
            val bmp = ExpressionStore.loadBitmap(this, expr)
            expressionPreviews[expr]?.setImageBitmap(bmp)
            val locked = Settings.faceTemplates(this)
                .containsKey(expr.name)
            expressionStatuses[expr]?.text = (if (bmp != null) {
                "Tersedia (${bmp.width}×${bmp.height})."
            } else {
                "Belum tersedia — fallback ke Idle."
            }) + if (locked) " Wajah terkunci ke sticker ini." else ""
            expressionImportButtons[expr]?.text =
                if (bmp != null) "Replace ${expr.label} PNG"
                else "Import ${expr.label} PNG"
            expressionRemoveButtons[expr]?.isEnabled = bmp != null
        }
        refreshManualPanel()
    }

    private fun refreshManualPanel() {
        if (!::manualPreview.isInitialized) return
        val bmp = ExpressionStore.loadBitmap(this, selectedManual)
        manualPreview.setImageBitmap(bmp)
        manualStatus.text = if (bmp != null) {
            "${selectedManual.label} (${selectedManual.fileName}) tersedia " +
                "(${bmp.width}×${bmp.height})."
        } else {
            "${selectedManual.label} (${selectedManual.fileName}) belum " +
                "tersedia — import dulu untuk memakai manual override."
        }
        manualImportButton.text =
            if (bmp != null) "Replace ${selectedManual.label} PNG"
            else "Import ${selectedManual.label} PNG"
        manualRemoveButton.isEnabled = bmp != null
        if (::manualLockButton.isInitialized) {
            val locked = Settings.faceTemplates(this)
                .containsKey(selectedManual.name)
            manualLockButton.text =
                if (locked) {
                    "Wajah terkunci ke ${selectedManual.label} — pindai ulang"
                } else {
                    "Kunci wajah ke sticker ${selectedManual.label}"
                }
        }
    }

    private fun applyManual(durationSec: Int) {
        if (!ExpressionStore.has(this, selectedManual)) {
            Toast.makeText(
                this, "Import ${selectedManual.label} PNG dulu",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        AppState.manualExpressionName = selectedManual.name
        AppState.manualUntilElapsedMs = if (durationSec <= 0) Long.MAX_VALUE
        else SystemClock.elapsedRealtime() + durationSec * 1000L
        Settings.save(
            this,
            lastManualExpression = selectedManual.name,
            manualDurationSec = selectedDurationSec
        )
        pushSettings()
        Toast.makeText(
            this,
            "Manual: ${selectedManual.label}" +
                if (durationSec <= 0) " (Until Changed)" else " ($durationSec detik)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyVoicePreset(preset: String) {
        when (preset) {
            "Quiet Room" -> Settings.save(
                this, sensitivity = 75, noiseRejection = 35,
                speechHoldMs = 300, holdMs = 500, agcEnabled = true,
                voicePreset = preset
            )
            "Noisy Room" -> Settings.save(
                this, sensitivity = 50, noiseRejection = 75,
                speechHoldMs = 400, holdMs = 700, agcEnabled = true,
                voicePreset = preset
            )
            "Gaming / Streaming" -> Settings.save(
                this, sensitivity = 62, noiseRejection = 88,
                speechHoldMs = 350, holdMs = 650, agcEnabled = false,
                voicePreset = preset
            )
            else -> Settings.save(
                this, sensitivity = 55, noiseRejection = 55,
                speechHoldMs = 350, holdMs = 600, agcEnabled = true,
                voicePreset = "Normal"
            )
        }
        pushSettings()
        Toast.makeText(this, "Preset Voice: $preset", Toast.LENGTH_SHORT).show()
        recreate()
    }

    private fun calibrateNeutral() {
        if (!AppState.faceAcquired) {
            Toast.makeText(
                this,
                "Tunggu status Face Acquired dulu (kamera aktif, wajah stabil)",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        AppState.calibrationRequested = true
        AppState.calibrationStatus =
            "Mengambil baseline wajah netral… tetap ekspresi biasa."
        Toast.makeText(
            this, "Kalibrasi dimulai: tetap wajah netral ~1 detik",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun pickExpression(expr: Expression) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, 10 + expr.ordinal)
    }

    private fun pickPng() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode in 10 until 10 + Expression.entries.size) {
            val expr = Expression.entries[requestCode - 10]
            val message = ExpressionStore.saveFromUri(this, expr, uri)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            refreshExpressions()
            refreshHomePreview()
            pushSettings()
            return
        }
        if (requestCode != 2) return
        val message = StickerStore.saveFromUri(this, uri)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        refreshStickerPreview()
        refreshHomePreview()
        pushSettings()
    }

    private fun overlayGranted() = AndroidSettings.canDrawOverlays(this)
    private fun cameraGranted() =
        checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    private fun micGranted() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshStatus() {
        if (!::homeStatusText.isInitialized) return
        val mode = when {
            !AppState.running -> "Mati"
            AppState.liveMode -> "LIVE Mode (terkunci)"
            else -> "Setup Mode (bisa digeser)"
        }
        if (currentTab == 0) {
            val missing = mutableListOf<String>()
            if (!overlayGranted()) missing += "overlay"
            if (!micGranted()) missing += "mikrofon"
            homeStatusText.text =
                "Overlay: $mode\n" +
                    "Microphone: ${if (AppState.running) AppState.vadState else "mati"}" +
                    " • ${AppState.audioStatus}\n" +
                    "Camera: ${AppState.cameraStatus}\n" +
                    "Ekspresi aktif: " +
                    "${Expression.fromName(AppState.activeExpressionName)?.label ?: "-"}" +
                    " (${AppState.activeDetectionSource})" +
                    if (missing.isNotEmpty())
                        "\n⚠ Izin belum lengkap: ${missing.joinToString(", ")}" +
                            " — buka bagian Izin di bawah."
                    else ""
            statusText.text =
                "Izin overlay: ${if (overlayGranted()) "diberikan" else "BELUM"} • " +
                    "mikrofon: ${if (micGranted()) "diberikan" else "BELUM"} • " +
                    "kamera: ${if (cameraGranted()) "diberikan" else "belum (opsional)"}"
        }
        if (currentTab == 1 && ::manualModeText.isInitialized) {
            val name = AppState.manualExpressionName
            val remainingMs = AppState.manualUntilElapsedMs -
                SystemClock.elapsedRealtime()
            manualModeText.text = when {
                name == null || remainingMs <= 0 -> "Mode: Auto"
                AppState.manualUntilElapsedMs == Long.MAX_VALUE ->
                    "Mode: Manual — ${Expression.fromName(name)?.label} (Until Changed)"
                else -> "Mode: Manual — ${Expression.fromName(name)?.label} " +
                    "(${(remainingMs + 999) / 1000} detik lagi)"
            }
        }
        if (currentTab != 2) return
        if (::cameraStatusText.isInitialized) {
            cameraStatusText.text =
                "Permission kamera: ${if (cameraGranted()) "diberikan" else "BELUM"}\n" +
                    "Camera Status: ${AppState.cameraStatus}"
        }
        if (::calibrationText.isInitialized) {
            val hasBaseline = Settings.blendshapeBaseline(this).isNotEmpty()
            calibrationText.text =
                (if (hasBaseline)
                    "Kalibrasi netral: baseline blendshape tersimpan."
                else "Kalibrasi netral: belum ada (ambang bawaan dipakai).") +
                    if (AppState.calibrationStatus.isNotEmpty())
                        "\n${AppState.calibrationStatus}" else ""
        }
        if (::debugText.isInitialized) {
            debugText.text = if (!Settings.debugEnabled(this)) {
                "Expression Test Mode mati. Nyalakan untuk mencoba " +
                    "ekspresi dan melihat blendshape, skor, confidence, " +
                    "stability, dan latency."
            } else {
                fun pct(v: Float) = if (v < 0f) "?" else "${(v * 100).toInt()}%"
                "Acquisition: ${AppState.faceAcquisitionState} • " +
                    "Camera Open: ${AppState.cameraOpenState} • " +
                    "FPS: ${"%.1f".format(AppState.cameraFps)}\n" +
                    "Face Lost Count: ${AppState.faceLostCount} • " +
                    "Blendshapes: ${AppState.blendshapeCount} • " +
                    "Calibration Quality: ${AppState.calibrationQuality} • " +
                    "Model Error: ${AppState.modelError.ifEmpty { "-" }}\n" +
                    "Face Detected: ${if (AppState.cameraFacePresent) "ya" else "tidak"}" +
                    " (${AppState.cameraLandmarkCount} landmark)\n" +
                    "Current Expression: " +
                    "${Expression.fromName(AppState.activeExpressionName)?.label ?: "?"}\n" +
                    "Candidate: ${AppState.cameraCandidateName ?: "-"} • " +
                    "Confidence: ${pct(AppState.cameraConfidence)} • " +
                    "Stability: ${pct(AppState.cameraStability)}\n" +
                    "Latency: " +
                    "${if (AppState.cameraLatencyMs >= 0) "${AppState.cameraLatencyMs} ms" else "-"}\n" +
                    "Source: ${AppState.activeDetectionSource} • " +
                    "Frames: ${AppState.cameraFramesProcessed}\n" +
                    "Input: ${AppState.cameraInputResolution} • " +
                    "Delegate: ${AppState.cameraDelegate}\n" +
                    "Frame Quality: ${AppState.cameraFrameQuality} • " +
                    "Last Face: ${AppState.cameraLastFaceAtMs}\n" +
                    "Problem Source: ${AppState.cameraProblemSource}\n" +
                    "Last State Change: ${AppState.lastStateChangeMs} • " +
                    "Detection Error: ${AppState.detectionError.ifEmpty { "-" }}\n\n" +
                    "Skor ekspresi:\n${AppState.expressionScoresText}\n\n" +
                    "Blendshape utama:\n${AppState.blendshapeText}"
            }
        }
        if (::micCalibrationText.isInitialized) {
            val floor = Settings.micCalibrationFloorDb(this)
            micCalibrationText.text =
                (if (floor > -90f)
                    "Kalibrasi mikrofon: noise floor ${"%.0f".format(floor)} dB."
                else "Kalibrasi mikrofon: belum ada.") +
                    if (AppState.micCalibrationStatus.isNotEmpty())
                        "\n${AppState.micCalibrationStatus}" else ""
        }
        if (::audioDebugText.isInitialized) {
            val confBars = (AppState.speechConfidence * 10).toInt()
                .coerceIn(0, 10)
            audioDebugText.text =
                "Microphone Status: ${AppState.audioStatus}\n" +
                    "Current Voice State: ${AppState.vadState}\n" +
                    "Speech Confidence: ${"█".repeat(confBars)}" +
                    "${"░".repeat(10 - confBars)} " +
                    "${(AppState.speechConfidence * 100).toInt()}% " +
                    "(${AppState.voiceReason})\n" +
                    "Current RMS: ${"%.0f".format(AppState.levelDb)} dB • " +
                    "Noise Floor: ${"%.0f".format(AppState.noiseFloorDb)} dB • " +
                    "SNR: ${"%.0f".format(AppState.levelDb - AppState.noiseFloorDb)} dB\n" +
                    "Detection Latency: " +
                    "${"%.1f".format(AppState.voiceLatencyMs)} ms/frame\n" +
                    "Voice Band: ${(AppState.voiceRatio * 100).toInt()}% • " +
                    "ZCR: ${"%.2f".format(AppState.zeroCrossingRate)} • " +
                    "Spectral Flux: ${"%.2f".format(AppState.spectralFlux)}\n" +
                    "Last Speech: ${AppState.lastSpeechAtMs} • " +
                    "Release Timer: ${AppState.releaseInMs} ms\n" +
                    "Detection Error: ${AppState.detectionError.ifEmpty { "-" }}\n" +
                    "Active Audio Effects: ${AppState.activeAudioEffects}"
        }
        if (::meterBar.isInitialized) {
            meterBar.progress = (AppState.intensity * 100).toInt()
            meterText.text =
                "${if (AppState.speaking) "SPEAKING" else "Idle"} • " +
                    "level ${"%.0f".format(AppState.levelDb)} dB • " +
                    "confidence ${(AppState.speechConfidence * 100).toInt()}%"
        }
    }

    private fun requestOverlay() {
        if (overlayGranted()) {
            Toast.makeText(this, "Izin overlay sudah diberikan", Toast.LENGTH_SHORT)
                .show()
            return
        }
        startActivity(
            Intent(
                AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun requestCamera() {
        if (cameraGranted()) {
            Toast.makeText(this, "Izin kamera sudah diberikan", Toast.LENGTH_SHORT)
                .show()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 3)
    }

    private fun requestMic() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(permissions.toTypedArray(), 1)
    }

    private fun startMode(live: Boolean) {
        if (!overlayGranted()) {
            Toast.makeText(
                this, "Berikan izin overlay dulu (Home → Status sistem → Izin)",
                Toast.LENGTH_LONG
            ).show()
            requestOverlay()
            return
        }
        if (!micGranted()) {
            Toast.makeText(
                this, "Berikan izin mikrofon dulu (Home → Status sistem → Izin)",
                Toast.LENGTH_LONG
            ).show()
            requestMic()
            return
        }
        val intent = Intent(this, OverlayService::class.java)
            .setAction(
                if (live) OverlayService.ACTION_LIVE
                else OverlayService.ACTION_SETUP
            )
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
        else startService(intent)
        Toast.makeText(
            this,
            if (live) "LIVE Mode: avatar terkunci, sentuhan tembus"
            else "Setup Mode: geser avatar dengan jari",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun pushSettings() {
        if (AppState.running) {
            startService(Intent(this, OverlayService::class.java)
                .setAction(OverlayService.ACTION_UPDATE))
        }
    }
}
