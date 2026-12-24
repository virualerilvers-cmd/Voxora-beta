# Rancangan Lock Suara ke Sticker (disetujui dirancang 2026-12-23, bangun setelah 2.5.0 beres)

## Konsep user
Upload/rekam suara sendiri untuk mengaktifkan sticker. Contoh: bilang
"HAH!" mengaktifkan sticker Syok. Pola sama seperti LOCK wajah:
per sticker ada tombol "Kunci suara ke sticker ini".

## Fitur yang diminta user
- Custom Sound Upload + Custom Sound Recording dari mikrofon
- Multiple Reference Samples per profil suara (target 3 contoh)
- Personalized Audio Recognition: pola spesifik user, bukan volume
- Audio Embedding + Few-Shot Recognition + Similarity Matching
- Adaptive Similarity Threshold + Sensitivity Control (slider)
- Real-Time Audio Detection, Noise Resistance (musik/percakapan)

## Rancangan Muse
- Entry: tab Avatar, tombol "Kunci suara ke sticker X" di tiap
  ekspresi dasar + manual terpilih (sejajar tombol kunci wajah).
- Layar rekam: 3 contoh suara pendek (maks ~1,5 dtk), meter level,
  putar ulang, hapus/ulang per contoh. Upload file audio opsional.
- Sidik jari lokal: MFCC/log-mel embedding per contoh, disimpan
  lokal sebagai angka (bukan upload). Pencocokan cosine similarity
  terhadap rata-rata contoh, ambang dari slider sensitivitas.
- Deteksi LIVE memakai AudioRecord yang sama dengan VoiceDetector
  (jangan buka mic kedua). Jendela geser, cooldown anti-spam.
- Prioritas: Manual > Lock Suara > Speaking > Kamera > Blink > Idle.
  Durasi tampil mengikuti Expression Hold.
- Batas jujur: suara pendek khas (teriakan, seruan, tepuk) cocok;
  bukan pengenalan kata/kalimat umum. Musik keras bisa false trigger
  pada sensitivitas tinggi; slider + 3 contoh mitigasinya.
- Status per sticker: "Suara terkunci (3 contoh)" / pindai ulang /
  hapus kunci suara.
