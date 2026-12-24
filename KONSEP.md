# Reactive Sticker LIVE — Konsep

_Ditulis 2026-12-22 dari penjelasan pemilik proyek. Tahap 1: konsep dan
spesifikasi. Belum ada fitur yang dibangun dari dokumen ini._

## Definisi

Reactive Sticker LIVE adalah aplikasi Android untuk menampilkan sticker 2D
interaktif pada siaran TikTok LIVE. Digunakan streamer yang ingin memiliki
karakter atau gambar 2D sebagai elemen visual tambahan di LIVE mereka.
Sticker harus selalu terlihat oleh penonton selama LIVE berlangsung.

## Dua kondisi utama

1. **Idle** — streamer diam: sticker tetap tampil dengan cahaya redup.
2. **Speaking** — streamer berbicara: sticker menjadi lebih terang dan
   bercahaya, lalu perlahan kembali redup setelah streamer berhenti
   berbicara.

## Deteksi suara

Aplikasi menggunakan mikrofon HP untuk mendeteksi suara streamer, dengan
upaya mengurangi pengaruh suara musik dan suara sekitar.

## Pengaturan pengguna

Pengguna bisa memilih gambar sticker sendiri dan mengatur:

- ukuran,
- posisi,
- tingkat kecerahan,
- sensitivitas suara,
- animasi.

## Tujuan

Sticker terasa hidup dan responsif terhadap streamer, tanpa perlu
dikontrol manual selama LIVE.

## Syarat mutlak: terlihat penonton

Sticker harus benar-benar terlihat oleh penonton LIVE, bukan hanya oleh
streamer di layar HP. Mekanisme output video harus dipastikan kompatibel
dengan TikTok LIVE. Ini keputusan arsitektur pertama yang harus dikunci,
karena menentukan seluruh bentuk aplikasi:

- **Overlay + LIVE mode Mobile gaming / bagikan layar**: sticker digambar
  sebagai overlay di atas layar; penonton melihatnya karena yang disiarkan
  adalah seluruh layar. Ringan, tetap memakai aplikasi TikTok.
- **Overlay + LIVE mode kamera**: TIDAK terlihat penonton. Overlay tidak
  masuk ke feed kamera, dan Android tidak menyediakan kamera virtual untuk
  aplikasi lain seperti TikTok.
- **RTMP / stream key**: aplikasi ini sendiri yang menyiarkan video
  (kamera/layar + sticker digabung) ke TikTok memakai stream key.
  Penonton pasti melihat sticker, tetapi butuh akses stream key (syarat
  akun/region TikTok), sebagian fitur aplikasi TikTok hilang, dan
  implementasinya jauh lebih berat.

## Status keputusan

- [x] Mode LIVE target: **Mobile gaming / bagikan layar** (diputuskan
  pemilik 2026-12-22). Arsitektur: overlay sticker di atas layar, ikut
  disiarkan karena mode ini membagikan seluruh layar. RTMP hanya jalur
  lanjutan bila kelak targetnya LIVE kamera.
- [x] Bentuk animasi: **glow + membesar sedikit** (diputuskan pemilik
  2026-12-22). Idle: ukuran normal, glow redup, animasi tenang.
  Speaking: glow di belakang sticker meningkat halus, sticker membesar
  sedikit dari ukuran normal, transisi tidak mendadak; saat suara
  berhenti glow dan ukuran perlahan kembali ke Idle. Efek terasa hidup
  tetapi tidak berlebihan, bukan jumpscare; transisi smooth dan natural.
- [x] Kondisi suara: **musik dari HP yang sama** (diputuskan pemilik
  2026-12-22) — kasus tersulit, karena mikrofon mendengar musik dari
  speaker HP sendiri. Rancangan awal: ambang sensitivitas yang bisa
  diatur, fokus rentang frekuensi suara manusia, peredam bising/echo
  bawaan Android, smoothing + hysteresis agar tidak berkedip. Pemisahan
  sempurna tidak dijanjikan; harus dibuktikan di HP asli. Opsi lanjutan
  bila perlu: tangkap audio internal HP (AudioPlaybackCapture) sebagai
  acuan untuk mengabaikan musik.
- [x] Format gambar: **satu gambar PNG transparan dari galeri**
  (diputuskan pemilik 2026-12-22). JPG tidak dipakai (tidak ada
  transparansi, tampil sebagai kotak). GIF animasi menyusul setelah
  versi dasar terbukti.
- [x] Posisi & ukuran: **geser langsung + slider ukuran, lalu kunci**
  (diputuskan pemilik 2026-12-22). Mode pengaturan: sticker digeser
  dengan jari, ukuran via slider, ada preview. Saat LIVE posisi/ukuran
  dikunci, tidak mudah tergeser sentuhan tidak sengaja, dan sentuhan
  diteruskan ke aplikasi di bawahnya (overlay tidak menerima sentuhan,
  `FLAG_NOT_TOUCHABLE`). Semua pengaturan sebelum LIVE.
