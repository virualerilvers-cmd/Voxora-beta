# Voxora

Aplikasi Android (Kotlin) untuk menampilkan avatar/sticker 2D interaktif pada
siaran TikTok LIVE mode Mobile gaming / bagikan layar. Konsep dan
keputusan spesifikasi: lihat `KONSEP.md`.

## Status: Voxora Mutakhir & Fleksibel 2.1.0 (belum terverifikasi perangkat)

Toolchain paling mutakhir atas perintah user 2026-12-23: AGP
9.5.3, Gradle 9.9.4, built-in Kotlin 2.5.0, compile/target SDK
36 (Android 16; platform 37 belum ada di kanal stabil), CameraX
1.6.2, MediaPipe 1.5.0. Fleksibilitas setting: kurva fade
opacity (Eksponensial/Halus/Linear/Cepat di awal/Cepat di
akhir), fade-in 0-5000 ms, fade-out 0-10000 ms, delay sebelum
fade-out 0-5000 ms, preview fade, membesar saat Speaking
0-25%, target FPS kamera 10-60, resolusi analisis
640x480/1280x720/1920x1080, delegate Otomatis/CPU saja,
smoothing ekspresi 0-100. Semua tersimpan dan berlaku langsung
(resolusi/delegate me-restart sesi kamera otomatis).

Package name/applicationId tetap `com.reactivesticker.live`;
data, PNG ekspresi, dan pengaturan pengguna lama dipertahankan.
Fitur Glow tetap dihapus (tidak dikerjakan lagi). minSdk naik ke
28 (Android 9+) atas izin user 2026-12-23 (HP target Android 16,
Dimensity 8400, RAM 12 GB; ukuran APK tidak dipermasalahkan).

- Satu pipeline kamera **MediaPipe Face Landmarker terbaru**
  (`com.google.mediapipe:tasks-vision:1.5.0`, model terbundel
  `assets/face_landmarker.task` 3,76 MB FaceMesh-V2, Apache-2.0)
  + **CameraX 1.6.2** ImageAnalysis RGBA_8888 target 1280x720,
  `STRATEGY_KEEP_ONLY_LATEST`, rotasi resmi CameraX mengikuti
  display, mode VIDEO sinkron di thread analisis khusus target
  ~30 fps adaptif, Bitmap jalur contoh resmi MediaPipe, OneEuro
  smoothing blendshape (eyeBlink mentah), head pose dari matriks
  transformasi wajah + landmark, kalibrasi 30 frame, GPU
  delegate fallback CPU sekali, lifecycle guard anti-race
  start/stop. Menggantikan Camera2 manual + YUV MediaImageBuilder
  640x480 ~10 fps (layar diagnosis A/B lama dipertahankan).
  Izin INTERNET/telemetri dari dependensi dibuang di manifest:
  frame wajah/suara tetap lokal, aplikasi tidak bisa online.
- `ExpressionAnalysisEngine` mengolah kombinasi blendshape
  relatif baseline wajah netral pengguna: Happy
  (mouthSmile+cheekSquint), Laughing (senyum kuat+jawOpen+eye
  squint), Surprised (eyeWide+browInnerUp+jawOpen, minimal 2
  indikator), Shocked (kombinasi sama jauh lebih kuat, gate dan
  ambang lebih ketat; mulut terbuka saja bukan Shocked), Angry
  (browDown+eye squint+mouthPress), Sad
  (browInnerUp+mouthFrown), Confused (asimetri alis+kemiringan
  kepala, eksperimental, ambang/durasi paling ketat), Blink
  (eyeBlink temporal, tidak saat Speaking/Manual), Sleepy (pola
  mata tertutup dominan/berulang dalam 3 detik, bukan satu
  kedipan panjang). Stunned, Excited, Smug, Shy, Embarrassed,
  Pout, Crying, Bored, Tired, Dizzy tetap manual karena
  indikatornya tidak cukup unik. Bukan pembaca emosi pasti.
- Kalibrasi personal: rata-rata blendshape ~10 frame wajah
  netral saat pengguna menekan tombol, disimpan lokal sebagai
  parameter angka (bukan foto/video), bisa kalibrasi ulang/hapus,
  dan tidak berubah sendiri saat ekspresi aktif.
- Stabilitas temporal: EMA, hysteresis, durasi minimum per
  ekspresi, expression hold, cooldown 600 ms, confidence dari
  skor+margin, detection-loss grace 900 ms lalu fallback. Durasi
  dari timestamp aktual frame.
- Expression Test Mode: Face Detected + jumlah landmark, Current
  Expression, Candidate, Confidence, Expression Stability,
  Detection Latency (diukur di aplikasi), Camera Status, skor
  per ekspresi (termasuk Stunned = manual), dan nilai blendshape
  utama. Avatar hanya berubah bila ambang confidence/stability
  terpenuhi.
- Prioritas Manual Override > Speaking > Camera Expression >
  Automatic Blink > Idle. Opacity Idle 70% / Speaking 100%,
  Transition In 300 ms / Out 700 ms tidak berubah. 21 ekspresi
  PNG, fallback berantai, overlay/drag/Lock/touch-through/
  foreground service/notifikasi dipertahankan.
- Voice Detection 2.0: satu AudioRecord VOICE_COMMUNICATION yang
  sama, NS/AEC/AGC bila tersedia dan belum aktif (status di Audio
  Debug Panel; AEC tidak menghilangkan semua suara media, tanpa
  internal audio capture). `VoiceAnalysisEngine` VAD lokal
  kombinasi fitur per frame 32 ms tanpa alokasi di loop: RMS,
  adaptive noise floor (tidak mengikuti bicara aktif, bising
  konstan menaikkan floor perlahan), SNR, rasio subband
  <300/300-3400/>3400 Hz, zero crossing rate, spectral flux,
  harmonicity autokorelasi, penalti bass-heavy/hiss. State
  manager: minimum speech duration, hysteresis, speech hold,
  release delay, cooldown. Pengaturan Detection Sensitivity,
  Noise Rejection, Speech Hold, Release Delay, Microphone
  Calibration (~2 detik ruangan tenang), AGC, preset Quiet Room /
  Normal / Noisy Room / Gaming-Streaming (paling ketat menolak
  musik/game, AGC mati), reset ke default, semua tersimpan.
  Audio Debug Panel: status mikrofon, RMS, noise floor, speech
  confidence + alasan, VAD state, latency per frame, voice state,
  efek audio aktif. Audio lokal per frame, tidak direkam/disimpan/
  diunggah. Bukan WebRTC VAD dan bukan klaim akurasi tertentu.
- UI/UX Redesign 2.0: bottom navigation Home (preview avatar,
  status kamera/mikrofon/sistem, Start/Stop, izin expandable) /
  Avatar (expression PNG manager, Auto Blink, Manual Override,
  PNG lama expandable) / Detection (Camera + Voice, sensitivitas,
  noise rejection, kalibrasi, Test Mode & Audio Debug expandable)
  / Settings (opacity, transisi, ukuran overlay, umum). Dark
  clean native View tanpa framework/library UI baru, cards radius
  16dp, accent terbatas, tanpa gradient/glow dekoratif/animasi
  latar. Semua halaman dibangun sekali dan hanya
  ditampilkan/disembunyikan: pindah tab tidak memulai ulang
  OverlayService, tidak membuat proses kamera/mikrofon baru, dan
  preview/status hanya diperbarui untuk halaman aktif.
- Detection Stabilization (audit bug): Speaking tidak lagi macet
  oleh ekor musik (bukti lemah hysteresis hanya menahan maks
  1,2 detik setelah speech kuat terakhir; level setara noise
  floor bukan speech; floor beradaptasi sangat perlahan terhadap
  bising konstan saat Speaking; confidence turun lebih cepat saat
  bukti hilang; thread mikrofon mati me-reset state, tidak
  meninggalkan Speaking). Kamera: MPImage ditutup di result
  listener agar buffer ImageReader bebas, watchdog frame timeout
  1,5 detik, rotasi sensor+display untuk kamera depan, ukuran
  YUV dipilih dari yang didukung perangkat. State deteksi
  dibersihkan saat service berhenti/mati agar status UI jujur.
  Debug menambah last speech, release timer, last state change,
  detection error, jumlah frame kamera; logging suara 1x/detik
  (tag VoxoraVoice).
- Offline AI Face Detection 2.0: MediaPipe Face Landmarker yang
  sudah ada diperkuat — GPU delegate dicoba dulu, gagal otomatis
  CPU (delegate aktif tampil di debug); model lokal terbundel,
  tidak diunduh runtime, lisensi Apache-2.0, tasks-vision 0.10.35
  (minSdk 24). Adaptive preprocessing tanpa upscaling/distorsi:
  rotasi sensor+display, ukuran YUV didukung perangkat terdekat
  640x480, pemulihan rotasi adaptif (wajah tak ditemukan >4 detik
  padahal frame mengalir -> coba orientasi berikutnya, kunci yang
  berhasil), validasi kualitas frame dari plane luma (peringatan
  gelap/terang/blur, sampling 1/10 frame). Debug: input
  resolution, delegate, frame quality, last successful detection,
  problem source (kamera/frame/model), latency, landmark,
  blendshape, camera error. Blendshape bukan bukti pasti emosi.
- Face Detection 3.0: akar masalah error berulang "deteksi wajah
  gagal sementara" adalah GPU delegate yang berhasil dibuat tapi
  gagal saat inference tanpa fallback; kini error inference GPU
  membuat ulang landmarker CPU sekali dan melanjutkan. Face
  Acquisition state machine (Camera Initializing, Searching Face,
  Face Found n/5, Face Acquired setelah 5 frame konsisten, Face
  Lost setelah ~1 detik hilang, Recovering Face, Camera Error)
  tanpa foto manual. Kalibrasi personal hanya dari frame Face
  Acquired berkualitas baik, bisa dibatalkan/diulang, indikator
  kualitas dari sebaran blendshape, baseline lokal tanpa
  foto/video. Recovery otomatis tanpa restart kamera berulang.
  Debug dashboard: acquisition, camera open state, FPS terukur,
  face lost count, blendshape count, calibration quality, model
  error, problem source spesifik (delegate/model/frame/kamera).
- Privasi/performa: analisis lokal, frame tidak disimpan/
  diunggah, kamera bisa dimatikan kapan saja, hormati concurrent
  camera Android; bila TikTok memakai kamera, fallback Voice +
  Manual dengan status jelas.

## Tahap 3 — gambar PNG pilihan pengguna

Tahap 2 terverifikasi di perangkat fisik pemilik (2026-12-22), termasuk
sticker benar-benar terlihat penonton di TikTok LIVE Mobile gaming dan
musik dari HP yang sama tidak memicu sticker sendiri.

- Pilih satu PNG transparan dari galeri; gambar disalin ke penyimpanan
  internal (maks. 1024 px, transparansi dipertahankan), ada pratinjau,
  dan tombol kembali ke sticker bawaan. Glow tetap di belakang gambar.

- Overlay sticker bawaan (placeholder prosedural) di atas aplikasi lain.
- Setup Mode: sticker digeser dengan jari, ukuran via slider.
- LIVE Mode: posisi/ukuran terkunci, sentuhan diteruskan ke aplikasi di
  bawahnya (`FLAG_NOT_TOUCHABLE`).
- Deteksi suara mikrofon: sumber `VOICE_COMMUNICATION`, Noise Suppression
  dan Acoustic Echo Canceler bila tersedia, rasio energi pita suara
  manusia 300-3400 Hz sebagai salah satu indikator, ambang adaptif,
  hysteresis, jeda tahan yang dapat diatur, smoothing.
- Animasi: idle glow redup ukuran normal; speaking glow meningkat dan
  sticker membesar sedikit; kembali ke idle perlahan setelah jeda.
- Foreground service tipe mikrofon + notifikasi (aksi Kunci/Berhenti),
  agar tetap berjalan saat berpindah ke TikTok.
- Pengaturan tersimpan: ukuran, sensitivitas, jeda, posisi, opacity reaktif,
  Idle/Speaking Opacity, durasi transisi, glow.

Belum ada: GIF, RTMP, banyak sticker.

## Izin Android

| Izin | Kegunaan |
| --- | --- |
| `SYSTEM_ALERT_WINDOW` | menggambar sticker di atas aplikasi lain |
| `RECORD_AUDIO` | mendeteksi suara streamer |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MICROPHONE` | service tetap berjalan di latar |
| `POST_NOTIFICATIONS` | notifikasi service (Android 13+) |

Tidak ada izin internet, aksesibilitas, atau akses berkas.

## Konfigurasi

| Komponen | Versi / nilai |
| --- | --- |
| Bahasa | Kotlin 2.0.21 |
| Android Gradle Plugin | 8.7.3 |
| Gradle (wrapper) | 8.9 |
| Java | 17 (Eclipse Temurin) |
| compileSdk / targetSdk | 35 (Android 15) |
| minSdk | 24 (Android 7.0) |
| applicationId | `com.reactivesticker.live` |
| versionName | `0.9.0-voxora-multimodal` |
| Dependensi library | ML Kit Face Detection 16.1.7 (on-device) |

## Build

Butuh JDK 17 dan Android SDK (platform 35, build-tools 35.0.0).
`local.properties` tidak disertakan karena berisi path SDK mesin
masing-masing; Android Studio membuatkannya otomatis saat proyek dibuka.

```bash
./gradlew assembleDebug
```

APK debug hasil build: `app/build/outputs/apk/debug/app-debug.apk`.
Di VM Muse gunakan `./build.sh` (menangani keunikan jaringan VM dan
menyalin APK ke `dist/`).
