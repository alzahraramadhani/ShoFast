# 01 — Product Requirements Document (PRD) & Spesifikasi Fitur ShoFast

Dokumen ini mendefinisikan visi produk, batasan keamanan anti-bot, serta spesifikasi fungsional lengkap dari **ShoFast** berdasarkan 4 layar desain Figma pada folder [`Docs/Design Figma`](Design%20Figma/):
- [`Home Page.svg`](Design%20Figma/Home%20Page.svg)
- [`Studio Page.svg`](Design%20Figma/Studio%20Page.svg)
- [`Batch Page.svg`](Design%20Figma/Batch%20Page.svg)
- [`Antrean Page.svg`](Design%20Figma/Antrean%20Page.svg)

---

## 1. Visi & Ringkasan Eksekutif

**ShoFast** adalah sistem otomasi konten **Shopee Affiliate Video** untuk penggunaan **pribadi / internal** multi-perangkat (misal Samsung Galaxy A53 & A54 milik pengguna sendiri dengan akun Shopee Affiliate berbeda). Aplikasi ini mengotomatiskan seluruh alur kerja affiliator dari hulu ke hilir:
1. Mengunduh video TikTok **tanpa watermark** dalam kualitas bersih (Clean HD MP4) serta mengekstrak thumbnail lokal permanen.
2. Membersihkan metadata & menerapkan mutasi mikro **anti-duplikat** via FFmpeg agar video dianggap 100% original oleh algoritma Shopee Video.
3. Membuat **caption & hashtag persuasif bergaya "racun Shopee"** secara otomatis dengan AI (`gemini-3.5-flash-lite`) yang unik untuk setiap video.
4. Menjadwalkan posting secara **acak terstratifikasi per perangkat (Anti-Bot Random Windowing)** di dalam rentang jam pilihan pengguna (misal: `5 video/hari` diacak antara `09:00 - 17:00 WIB` per HP).
5. Mengeksekusi upload ke aplikasi resmi **Shopee Android (`com.shopee.id`, Bahasa Indonesia)** dan menyematkan **1–6 produk keranjang affiliate** secara otomatis menggunakan Android **Accessibility Service** dengan perilaku menyerupai manusia.

---

## 2. Prinsip Utama Keamanan Anti-Bot (Wajib Dipatuhi)

Berdasarkan analisis mendalam terhadap sistem deteksi bot Shopee (`af-ac-enc-dat`, `x-sap-ri`, TLS fingerprinting, dan pelacakan pola waktu):
1. **DILARANG menembak Internal API Shopee secara langsung** menggunakan cookie WebView/session hijacking untuk upload maupun sinkronisasi komisi, karena berisiko tinggi memicu Captcha berulang, logout paksa, hingga pembatasan/banned akun (`F01`/`D01`).
2. **DILARANG melakukan scraping layar halaman Komisi Affiliate Shopee** via Accessibility Service, karena menambah jejak interaksi non-manusia pada WebView sensitif Shopee.
3. **Tanpa Fitur / Tab Komisi di ShoFast**: Sesuai keputusan desain terbaru, tab `Komisi` dan kartu statistik komisi di Home telah dihapus. Pengecekan komisi real-time dilakukan secara **manual** oleh pengguna langsung di aplikasi Shopee agar akun 100% terbebas dari jejak interaksi mencurigakan.
4. **Jadwal Upload Tidak Pernah Kaku/Robotik**: Sistem menggunakan algoritma *Stratified Random Windowing* per perangkat (`target_device_id`) dengan variasi menit & detik acak serta jeda cooldown minimum ≥ 45 menit antar video pada akun/HP yang sama.
5. **Humanized Interaction**: Setiap ketukan, pengetikan, dan transisi layar pada Accessibility Service memiliki jeda acak (1.8–4.2 detik) dan variasi koordinat sentuhan (`±12px`).

---

## 3. Spesifikasi Fungsional Per Halaman (4 Layar)

### 3.1. Home Page (`HomeScreen`)
Referensi visual: [`Home Page.svg`](Design%20Figma/Home%20Page.svg)

| Komponen UI | Spesifikasi Fungsional |
|---|---|
| **Header Bar** | Logo ShoFast (ikon petir "VOLT"), judul `ShoFast`, ikon lonceng notifikasi (titik indikator merah berbasis `is_read = false` dari `automation_logs` untuk riwayat peringatan/error), dan avatar profil pengguna (membuka dialog **Server Pairing & Device Settings**: Base URL FastAPI + 256-bit Device Token + identitas HP aktif A53/A54). |
| **Accessibility Service Status Banner** | Menampilkan status real-time apakah `ShoFastAccessibilityService` aktif (`Aktif` hijau) atau mati (`Nonaktif` merah). Tombol `Cek Izin >` membuka dialog **5-Permission + Samsung OneUI Health Checker** (Accessibility, Overlay `SYSTEM_ALERT_WINDOW`, Exact Alarm, Battery Unrestricted / Deep Sleeping Apps, `POST_NOTIFICATIONS`, plus panduan *Allow Restricted Settings* Android 13+). |
| **Jadwal Berikutnya** | Menampilkan 1 item antrean paling dekat milik HP aktif (`target_device_id`) dari status `scheduled` / `ready`:<br>- Pill waktu merah (`20:00 WIB (Dalam 45 Menit)` dihitung dinamis dari `scheduled_at`).<br>- Pill status (`• Siap Tayang` jika video MP4 sudah ada di *app-private staging*, atau `• Mengunduh` jika masih diproses).<br>- Thumbnail lokal/tercache, judul video, jumlah produk disematkan (`2 Produk Disematkan`), dan nomor urut antrean (`Video #08` dari `sequence_number`).<br>- Tombol **`Jalankan Manual`**: Memicu countdown overlay 10 detik dan langsung mengeksekusi upload video ini.<br>- Tombol **`Edit Post`**: Membuka item di Studio Page dalam mode edit. |
| **Aksi Cepat** | - Tombol merah **`Buat Post Baru`**: Navigasi ke tab `Studio`.<br>- Tombol putih **`Batch Ingestion`**: Navigasi ke halaman `Batch`. |
| **Aktivitas Terakhir** | Menampilkan 2–3 log terbaru dari Room/PostgreSQL `automation_logs` (misal: *"Kipas Angin Leher Portable — Berhasil diunggah ke Shopee Video"*). Link `Semua Log` membuka sheet log lengkap (dan menandai notifikasi sebagai telah dibaca). |
| **Floating Bottom Navigation** | Pill melayang gelap (`#161719`) dengan **3 menu utama**: `Home`, `Studio`, dan `Antrean` (dengan badge merah jumlah antrean `Terjadwal`). |

---

### 3.2. Content Studio Page (`StudioScreen`)
Referensi visual: [`Studio Page.svg`](Design%20Figma/Studio%20Page.svg)

Digunakan untuk membuat 1 postingan Shopee Video secara mendetail (single-post mode) atau mengedit post yang sudah dijadwalkan.

1. **Pemilih Target Perangkat**: Chip ringkas di bagian atas form untuk memilih target HP (`Samsung A53` / `Samsung A54`, default HP yang sedang aktif).
2. **Langkah 1 — Sumber Video TikTok**:
   - Input teks URL TikTok (mendukung `vt.tiktok.com/...`, `vm.tiktok.com/...`, dan URL penuh `tiktok.com/@user/video/...`) lengkap dengan tombol *Paste from Clipboard*.
   - Tombol **`Fetch Video (Tanpa Watermark)`**: Memanggil endpoint backend `POST /api/v1/tiktok/fetch` (terproteksi validasi domain/SSRF dan deteksi duplikat `tiktok_video_id` per perangkat).
   - Setelah sukses, tampilkan **Card Pratinjau Video**: thumbnail dari endpoint lokal `/api/v1/thumbnails/{task_id}` dengan tombol *Play* (membuka `Pratinjau Full` Media3 ExoPlayer internal memakai signed URL), badge `Watermark Removed (Clean HD)`, judul/deskripsi asli TikTok, `@author`, ukuran file (MB), resolusi (MP4 1080p), dan indikator `✓ Siap Unduh`.
3. **Langkah 2 — Caption & Hashtag**:
   - Input `Masukkan Kata Kunci` (opsional, sebagai konteks gaya/keunggulan produk, misal: *Serum Jerawat, Ampuh 7 Hari, Hemat 50%*).
   - Tombol **`Generate Caption & Hashtag`**: Memanggil endpoint `POST /api/v1/ai/generate-caption` dengan konteks judul TikTok + daftar produk Shopee yang sudah ditambahkan.
   - Kotak pratinjau caption yang dapat diedit langsung oleh pengguna (`[HOOK] ...`, body, CTA) + tombol `Salin` + chip hashtag yang bisa ditambah (`+ Tambah Tag`) atau dihapus.
4. **Langkah 3 — Produk Affiliate (1 s/d 6 Produk)**:
   - Mendukung penambahan **1 hingga 6 tautan produk Shopee** per video (batas aman & optimal tampilan keranjang Shopee Video).
   - Tombol `+ Tambah Produk Lain` membuka modal input link Shopee (`https://shopee.co.id/...` atau `https://s.shopee.co.id/...`).
   - Backend mengekstrak metadata produk secara aman (nama wajib, `shop_id`, `item_id`; harga, harga coret, estimasi komisi bersifat opsional bila tersedia publik) dan menampilkannya dalam daftar kartu produk dengan tombol hapus (ikon tempat sampah).
5. **Langkah 4 — Waktu Posting**:
   - Dropdown/Picker tanggal & jam posting (dengan zona waktu `WIB`).
   - Toggle **`Posting Langsung Sekarang`**: Subteks *"Abaikan antrean & jalankan Autopilot Shopee Video saat ini juga"*. Jika aktif, video langsung dipre-download dan memicu proses Autopilot Accessibility sesaat setelah tombol simpan ditekan.
6. **Tombol Utama**: **`SIMPAN KE ANTREAN POSTING`** (atau `POSTING SEKARANG` jika toggle aktif). Pada Mode Edit, sistem otomatis membatalkan alarm lama & mengganti file staging lama jika URL video berubah. Tombol `Reset Form` di pojok kanan atas membersihkan seluruh input.

---

### 3.3. Batch Ingestion Page (`BatchScreen`)
Referensi visual: [`Batch Page.svg`](Design%20Figma/Batch%20Page.svg)

Digunakan untuk mengimpor puluhan pasang video & produk secara masal dalam sekali kerja (maksimal 50 baris per batch), dilengkapi penjadwalan acak anti-bot per HP.

1. **Pemilih Target Perangkat**: Chip pemilih target HP (`Samsung A53` / `Samsung A54`, default HP aktif).
2. **Bagian 1 — Input Link Masal**:
   - Subteks aturan: *"Mendukung 1–6 link produk per baris, dipisah koma setelah tanda `|`."*
   - Kotak format baku: `Link TikTok | Link Produk 1, Link Produk 2`.
   - Editor teks bernomor baris (`01`, `02`, `03`, ...) dengan badge real-time di kanan atas (`• 3 Pasang Terdeteksi`) dan highlight baris invalid secara langsung.
   - Tombol bantuan `Bersihkan` dan `Isi Sampel Link`.
3. **Bagian 2 — Jadwal Acak Anti-Bot (`Stratified Random Windowing` • `WIB Timezone`)**:
   - **Target Posting Harian**:
     - `3 Video / Hari` (`Rekomendasi Aman` — distribusi merata di 3 jendela waktu acak)
     - `5 Video / Hari` (frekuensi tinggi dengan jeda acak otomatis)
     - `Kustom Target`: Pengguna bebas memasukkan angka `N vid` (misal: `4 vid`).
   - **Rentang Jam Aktif**:
     - Input `DARI JAM` (default `09:00 AM` / `09:00 WIB`)
     - Input `SAMPAI JAM` (default `05:00 PM` / `17:00 WIB`)
   - **Info Keamanan**: *"Waktu posting diacak hingga menit & detik tiap hari dengan cooldown minimum 45 menit antar posting untuk menghindari deteksi bot."* Jika jumlah video melebihi target harian (atau slot pada hari itu sudah terisi untuk perangkat tersebut), sisa antrean otomatis digeser (*spill-over*) ke hari-hari berikutnya dengan jam acak yang berbeda.
4. **Bagian 3 — Smart Per-Video AI Caption & Hashtag**:
   - Input `Masukkan Kata Kunci / Gaya Bahasa` (opsional, berlaku sebagai arahan gaya/CTA global untuk batch tersebut).
   - Saat proses batch dijalankan, **FastAPI + Gemini AI** membuatkan **caption & hashtag yang UNIK untuk masing-masing baris video** berdasarkan *Nama Produk Shopee* dan *Judul Asli TikTok* baris tersebut, sehingga tidak terjadi duplikasi teks caption antarpengunggahan.
   - Kotak `Pratinjau Caption Shopee Video` menampilkan contoh hasil generasi untuk baris pertama sebagai preview cepat.
5. **Tombol Utama**: **`PROSES & BUAT ANTREAN MASAL`**. Mengembalikan `202 Accepted` dan menampilkan progress *crash-recoverable* real-time per baris via SSE/polling + tombol retry khusus baris yang gagal.

---

### 3.4. Manajemen Antrean Page (`QueueScreen`)
Referensi visual: [`Antrean Page.svg`](Design%20Figma/Antrean%20Page.svg)

1. **Header**: Judul `Manajemen Antrean`, total penghitung `Total N Video`, dan chip filter perangkat (`HP Ini` / `Semua HP`).
2. **Tab Filter Horizontal** dengan badge penghitung:
   - `Terjadwal` (mencakup status `scheduled`, `downloading`, `ready`)
   - `Diproses` (status `processing` — sedang dieksekusi oleh Accessibility Service)
   - `Berhasil` (status `completed` — sudah terunggah & file lokal sudah dihapus)
   - `Gagal` (status `failed` — gagal setelah auto-retry maksimal 2x, serta riwayat `cancelled` manual)
3. **Kartu Video Antrean**:
   - Thumbnail video lokal/tercache + durasi di pojok kanan bawah (`0:45`).
   - Judul video, jadwal tayang (`Hari Ini, 20:00 WIB` / `Besok, 11:24 WIB`), badge status (`• Siap Tayang`, `• Terjadwal`, `• Menunggu Retry (1/2)`, `• Gagal`, `• Dibatalkan`), badge perangkat target (`A53`/`A54`), serta badge jumlah produk (`2 Produk`).
   - Menu titik tiga (`⋮`):
     - `Jalankan Sekarang` (untuk item `Terjadwal` milik HP ini)
     - `Edit di Studio`
     - `Jadwalkan Ulang Acak` (Reschedule)
     - `Coba Ulang (Retry)` (untuk item `Gagal` / `Dibatalkan`)
     - `Hapus dari Antrean` (sekaligus membatalkan alarm & menghapus file MP4 lokal jika ada)
4. **Floating Action Button**: `+ Tambah Video` merah di kanan bawah (mengarah ke `Studio` atau pilihan `Studio / Batch`).

---

## 4. Alur Eksekusi Autopilot & Penanganan Kegagalan

1. **Eager Pre-Download ke App-Private Staging**: Begitu item antrean dibuat/diproses saat PC lokal (atau VPS) menyala, HP target segera mengunduh MP4 hasil FFmpeg + thumbnail lokal ke **app-private staging** (`getExternalFilesDir(DIRECTORY_MOVIES)`) dan menyimpannya ke **Room Offline DB** + mendaftarkan `AlarmManager`. Dengan pola ini, **PC lokal bisa dimatikan 3–5 hari penuh** tanpa mengganggu jadwal posting, dan Galeri publik HP tetap bersih dari video masa depan.
2. **Just-in-Time MediaStore Publish & Alur Keyguard HP Harian**:
   - `AlarmManager` (`setExactAndAllowWhileIdle`) membangunkan `AutopilotForegroundService`.
   - Karena Samsung A53 & A54 adalah **HP harian ber-PIN/Sidik Jari**, jika `KeyguardManager.isKeyguardLocked` bernilai `true`, ShoFast **tidak** memaksa klik di balik lock screen. Sistem mengirim notifikasi Heads-Up/Full-Screen prioritas tinggi (*"Waktunya Posting Video #N — Buka kunci layar untuk memulai"*) dan menunggu event `ACTION_USER_PRESENT` dengan *grace window* 10 menit.
   - Setelah layar tidak terkunci, sistem memunculkan **Floating Overlay Countdown 10 Detik** dengan tombol **`[Tunda 5 Menit]`**, **`[Batal]`**, dan **`[Jalan Sekarang]`**:
     - **`[Tunda 5 Menit]`**: Menggeser jadwal `+5 menit` (+ jitter acak 15–45 detik).
     - **`[Batal]`**: **Auto-Reschedule** item ke slot acak valid berikutnya di hari yang sama/besok (komputasi lokal jika PC mati, lalu sinkron ke FastAPI saat online). File MP4 di *app-private staging* **dipertahankan**.
   - Ketika hitungan mundur habis, Android melakukan **Just-in-Time MediaStore Publish** (`IS_PENDING = 1 -> 0`) 3 detik sebelum meluncurkan `com.shopee.id` sehingga video dijamin berada di posisi #1 paling kiri-atas Galeri Android 11–14, lalu menampilkan **Mini Floating HUD** langkah `1/7`–`7/7` beserta tombol darurat `[STOP]`.
3. **Kebijakan Kegagalan Parsial Keranjang (`STATE_5`)**:
   - Jika 1–6 produk disematkan dan sebagian produk gagal (stok habis/tidak ditemukan/non-affiliate), ShoFast **tetap melanjutkan posting selama minimal 1 produk berhasil disematkan** sambil mencatat produk yang gagal sebagai `warning` di `automation_logs`. Jika **0 produk** berhasil disematkan, upload dibatalkan.
4. **Auto-Cleanup & Sinkronisasi Offline**: Segera setelah konfirmasi upload selesai di Shopee Video, status berubah menjadi `completed` di Room DB (langsung sinkron ke FastAPI/PostgreSQL saat online) dan file MP4 di `MediaStore` maupun *app-private staging* **otomatis dihapus**.
5. **Auto-Retry & Proteksi Captcha**: Jika eksekusi gagal karena error transien (jaringan lambat, popup iklan tak dikenal, timeout > 25 detik), sistem menutup Shopee dengan aman dan menjadwalkan ulang otomatis **5 menit + jitter acak** (maksimal **2x**). Jika terdeteksi kata kunci `"Verifikasi"`, `"Captcha"`, `"Puzzle"`, `"Geser"`, atau `"Login"`, otomasi **berhenti seketika tanpa auto-retry** dan memicu notifikasi merah untuk ditangani manual.
