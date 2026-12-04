# KataKlik learn mode untuk RVX

Hanya satu fitur: belajar lewat subtitle. Nama dan ikon aplikasi tetap YouTube. Tombol Download bawaan tidak diubah.

## Perilaku
- Layar POTRET: tombol ":" OFF, caption YouTube normal.
- Layar LANDSCAPE/fullscreen: tombol ":" otomatis ON (kotak biru), caption YouTube tidak dinyalakan otomatis,
  subtitle KataKlik tampil (selalu Inggris: asli -> auto-sub Inggris -> terjemahan otomatis ke Inggris).
- Subtitle disusun per KALIMAT. Latar hitam per baris seperti CC YouTube.
- Ketuk kata: hijau + video pause + gelembung arti. Ketuk di luar: lanjut.
- Tombol « N dtk / N dtk » (tap to seek) muncul bersama kontrol pemutar.
- TAHAN tombol ":" = Pengaturan.

## Pengaturan (tersimpan permanen)
Font, latar subtitle, garis tepi, bayangan, posisi subtitle, tap to seek, panjang subtitle,
tahan setelah kalimat selesai, Refresh subtitle, Riwayat kata, Export Excel, Kembalikan tampilan standar.

## Sumber subtitle (2 lapis)
1. Layer 1: subtitle bawaan YouTube (cara lama di LearnCaptions: player API, get_transcript, dll.).
2. Layer 2: kalau layer 1 gagal, auto-sub "English (auto-generated)" diambil lewat YouTube asli di latar belakang
   (cara dari program SubGrab). Aplikasi membuka halaman m.youtube.com video yang sama di WebView tersembunyi
   (bisu, di luar layar), meminta player halaman itu memuat auto-sub, lalu menangkap jawaban timedtext yang
   diunduh player sendiri (lengkap dengan token miliknya). ReVanced tetap memutar video seperti biasa.
   Hanya bahasa Inggris. Setelah selesai, WebView dibuang.

Di Pengaturan (tahan tombol ":"):
- "Layer 2 (auto-sub)" menampilkan status langsung: membuka YouTube, iklan, memuat video, mengambil, selesai
  atau gagal, dengan hitungan langkah [n/40].
- "Layer 2 (auto-sub latar belakang): ON/OFF" - saklar. Bawaan ON.
- "Scrape ulang (video ini)" - langsung jalankan Layer 2 untuk video yang sedang diputar.
- "Tampilkan jendela Layer 2" - memunculkan jendela kecil WebView di layar untuk mengintip kalau gagal.
- "Kalimat per tampilan" 1-3: 1 = satu kalimat (berhenti di . ? !), 2-3 = beberapa kalimat digabung jadi satu
  tampilan (tidak melewati jeda panjang dan tidak lebih dari kalimat x "Panjang subtitle").
- "Posisi subtitle: BAWAH/TENGAH" - tengah = di tengah layar. Mode bawah tetap memakai slider tinggi dari bawah.
- "Panjang subtitle" (huruf) tetap mengatur seberapa panjang satu potongan: kecil = pendek, besar = kalimat utuh.

## Layer 2: 2 mode + tahan subtitle (baru)
Subtitle hasil Layer 2 sebelumnya bisa teracak (teks bergulir berulang) dan hilang sendiri 2-3 detik.
Sekarang ada dua mode di Pengaturan (tahan tombol ":") bagian "Layer 2 (auto-sub)":

- "Mode Layer 2: NORMAL (tap biasa, tanpa mesin)" - susunan lama, tap kata seperti biasa. Subtitle tidak
  collapse (lihat "Tahan subtitle" di bawah).
- "Mode Layer 2: ENGINE (disaring Clean-Auto-Subs)" - teks hasil Layer 2 DIMASUKKAN DULU ke mesin
  Clean-Auto-Subs (port Java, MIT) baru hasil saringannya tampil di layar. Bawaan: ENGINE.
  Yang dikerjakan mesin: buang teks bergulir yang berulang, buang [Music] dkk, kelompokkan per jeda ucapan,
  potong cue per tata bahasa (tidak memotong "a lot | of", "to | go", kata sandang, dst), perbaiki cue
  terlalu pendek/cepat, atur waktu tampil tanpa tumpang tindih, maks 2 baris x 42 huruf.
  Kalau mesin gagal, otomatis kembali ke susunan NORMAL.
- "Tahan subtitle sampai teks berikutnya (Layer 2): ON/OFF" - bawaan ON. Subtitle tidak lagi hilang di
  ~2,5 detik: tetap tampil sampai teks berikutnya muncul (maks 12 dtk di jeda sangat panjang).
- Subtitle yang sudah didapat disimpan per video (6 video terakhir) supaya tidak hilang / diulang dari
  nol kalau id video sempat berkedip. "Refresh subtitle" dan "Scrape ulang" tetap mengosongkannya.
- Layer 2 sekarang juga membaca format srv3 (waktu per kata di <s t="...">), bukan hanya json3.

## Build otomatis dari ZIP (GitHub Actions)
1. Upload file `build-from-zip.yml` SEKALI ke repo di `.github/workflows/build-from-zip.yml`.
2. Upload zip proyek ini ke FOLDER UTAMA repo. Workflow jalan sendiri: extract -> build patch (.mpp) ->
   ambil YouTube dasar (versi di `build.config`, bawaan 20.05.46) -> patch dengan Morphe CLI -> APK penuh.
3. Hasil: tab Actions > run terbaru > Artifacts, dan di Releases.
4. Kalau unduhan otomatis YouTube gagal, taruh file YouTube (.apk/.apkm/.xapk) di folder `base/` pada repo
   lalu jalankan ulang (Actions > Run workflow).
5. Patch GmsCore butuh microG terpasang di HP agar bisa login.

Belum dikompilasi/diuji di perangkat. Engine (CleanAutoSubs.java) sudah diuji di JVM: keluaran identik dengan
Clean-Auto-Subs.py asli pada transkrip contoh (118 cue, 0 selisih) + 3 tes unit.
