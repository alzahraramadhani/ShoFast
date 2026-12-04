# 06 — Design System & Spesifikasi UI/UX Jetpack Compose (ShoFast)

Dokumen ini memetakan seluruh token desain visual (warna, tipografi, bentuk, bayangan) dan hierarki komponen Jetpack Compose yang diekstrak **langsung dan akurat 100%** dari 4 desain Figma terbaru di [`Docs/Design Figma/`](Design%20Figma/) (`Home Page.svg`, `Studio Page.svg`, `Batch Page.svg`, `Antrean Page.svg`).

---

## 1. Design Tokens (Warna, Tipografi & Bentuk)

### 1.1. Palet Warna (`Color.kt`)
Diekstrak langsung dari atribut hex aktual di dalam 4 file Figma `.svg`:

| Token | Kode Hex | Penggunaan |
|---|---|---|
| `ShoFastRed` | `#CD2F34` | Warna merah utama di seluruh 4 halaman: tombol CTA utama (`Fetch Video`, `SIMPAN KE ANTREAN`, `PROSES & BUAT ANTREAN MASAL`), badge merah, teks penegasan anti-bot (`#D62828` aksen di Batch). |
| `ShoFastRedSoft` | `#FDECEB` | Latar tag hashtag (`#RacunShopee`), info box anti-bot di Batch, badge nomor langkah, dan pill `Reset Form`. |
| `BackgroundCream` | `#FBF9F7` | Latar belakang kanvas utama aplikasi (krem hangat sangat lembut). |
| `SurfaceWhite` | `#FFFFFF` | Latar kartu utama (`Jadwal Berikutnya`, `Aksi Cepat`, `Aktivitas Terakhir`, form step cards). |
| `InputBackground` | `#F4F1ED` | Latar kolom input teks, kotak preview caption, pemilih jam (`#F7F5F4` untuk kartu editor kode link masal di Batch). |
| `NavDarkPill` | `#161719` | Kapsul navigasi melayang di bawah (*Floating Bottom Nav*) & tombol sekunder gelap (`Generate Caption`, `Jalankan Manual`). |
| `StatusGreen` | `#2E7D32` | Teks & ikon status `Aktif`, `Siap Unduh`, dan centang aktivitas berhasil. |
| `StatusGreenBg` | `#E8F5E9` | Latar pill status hijau (`Aktif`, `• Siap Tayang`, tab `Berhasil`). |
| `TextPrimary` | `#1E2022` | Judul halaman, jam aktif, judul video (`#171717` pada teks editor Batch). |
| `TextSecondary` | `#686E74` | Subjudul, label form, timestamp aktivitas (`#7A7F85` untuk label mikro & `#9EA3A8` untuk ikon/placeholder redup). |
| `BorderSubtle` | `#E5E5E5` | Garis tepi tipis (`1.dp`) pada kartu putih & tombol sekunder (`#EAEEF4` pada pemisah halus). |

### 1.2. Bentuk & Elevasi (`Shape.kt`)
- **Card Utama**: `RoundedCornerShape(20.dp)` dengan border `1.dp` (`#E5E5E5` / `#EAEEF4`) dan elevasi halus `2.dp`.
- **Input Field & Kotak Preview**: `RoundedCornerShape(14.dp)`.
- **Tombol CTA Utama**: Tinggi `52.dp`, `RoundedCornerShape(14.dp)`, teks tebal sesuai Figma.
- **Badge / Pill / Filter Tab**: `RoundedCornerShape(50)` (Kapsul penuh).
- **Floating Bottom Nav Bar**: Mengambang dengan margin bawah `16.dp` dan horizontal `24.dp`, tinggi `64.dp`, sudut `RoundedCornerShape(32.dp)`, latar `#161719`.

### 1.3. Tipografi (`Type.kt`)
Menggunakan font sans-serif modern yang bersih (**Plus Jakarta Sans** yang dibundel di `res/font/`):
- **Brand Title (`ShoFast`)**: `20.sp`, Bold (`700`).
- **Page Header**: `22.sp`, Bold (`700`), tracking `-0.3.sp`.
- **Section Title**: `16.sp`, SemiBold (`600`).
- **Card Title**: `14.sp` – `15.sp`, SemiBold (`600`).
- **Body / Caption**: `13.sp` – `14.sp`, Regular (`400`).
- **Micro Label / Badge**: `11.sp`, Medium/SemiBold (`500`–`600`).

---

## 2. Pemetaan Komponen Jetpack Compose per Layar (4 Layar)

### 2.1. `ShoFastTopBar` & `FloatingBottomNavBar` (Global Shell)
- **`ShoFastTopBar`**: Logo `ShoFast` + ikon petir merah-putih di kiri; ikon lonceng notifikasi (dengan titik indikator merah berbasis `is_read = false`) + avatar lingkaran (dapat diklik untuk membuka dialog **Server Pairing & Device Settings**: Base URL FastAPI, 256-bit Device Token, serta label perangkat A53/A54) di kanan.
- **`FloatingBottomNavBar`**: **3 item menu** (`Home`, `Studio`, `Antrean` + red badge counter dinamis).

### 2.2. `HomeScreen` ([`Home Page.svg`](Design%20Figma/Home%20Page.svg))
1. `AccessibilityStatusCard`: Mengamati state `AccessibilityService` secara real-time via `LifecycleEventEffect(ON_RESUME)`. Tombol `Cek Izin >` membuka dialog pengecekan **5 izin + Samsung OneUI Health Checker** (Accessibility, Overlay, Exact Alarm, Battery Unrestricted / Deep Sleeping Apps, `POST_NOTIFICATIONS`, serta panduan *Allow Restricted Settings*).
2. `NextScheduleCard` (`Jadwal Berikutnya`): Menampilkan antrean `scheduled`/`ready` terdekat milik HP aktif dengan hitung mundur menit (`20:00 WIB (Dalam 45 Menit)`), badge `• Siap Tayang`, jumlah produk (`2 Produk Disematkan`), nomor video (`Video #08`), tombol hitam `▷ Jalankan Manual`, dan tombol putih `✎ Edit Post`.
3. `QuickActionsRow` (`Aksi Cepat`): Kartu gradien merah `Buat Post Baru` (navigasi ke `Studio`) & kartu putih `Batch Ingestion` (navigasi ke `Batch`).
4. `RecentActivitySection` (`Aktivitas Terakhir`): List 2–3 item terbaru dari `automation_logs` + link `Semua Log` (yang menandai log sebagai telah dibaca).

### 2.3. `StudioScreen` ([`Studio Page.svg`](Design%20Figma/Studio%20Page.svg))
- Header `Content Studio` (`Buat Postingan Satuan Otomatis`) + pill `Reset Form` + chip ringkas pemilih **Target HP** (`Samsung A53` / `Samsung A54`, default HP aktif).
- `StepBadge(number = 1..4)` (lingkaran `#FDECEB` dengan angka `#CD2F34`) di setiap kartu langkah:
  1. `TikTokSourceStepCard`: Input URL + tombol paste + CTA `Fetch Video (Tanpa Watermark)` + `CleanHdPreviewCard` (thumbnail lokal `/api/v1/thumbnails/{task_id}`, badge `Watermark Removed (Clean HD)`, author, ukuran/resolusi, link `Pratinjau Full` via Media3 ExoPlayer).
  2. `CaptionHashtagStepCard`: Input kata kunci + tombol gelap `✨ Generate Caption & Hashtag` + box preview editable + tombol `Salin` + `FlowRow` chips hashtag + `+ Tambah Tag`.
  3. `AffiliateProductsStepCard`: Daftar produk (1 s/d 6 item) + tombol dashed `+ Tambah Produk Lain` (membuka BottomSheet input URL produk Shopee). *(Badge persentase komisi & harga coret opsional bila metadata publik tersedia).*
  4. `PostingScheduleStepCard`: Date-Time Picker `WIB` + Switch `Posting Langsung Sekarang` *(subteks: "Abaikan antrean & jalankan Autopilot Shopee Video saat ini juga")*.
- CTA Bawah: `SIMPAN KE ANTREAN POSTING`.

### 2.4. `BatchScreen` ([`Batch Page.svg`](Design%20Figma/Batch%20Page.svg))
- Top bar lokal dengan tombol `←` kembali, judul `Batch Ingestion` (`Otomatisasi posting multi-link`), `Reset Form`, serta chip pemilih **Target HP** (`Samsung A53` / `Samsung A54`).
- `BulkLinkInputCard` (`Input Link Masal`):
  - Badge dinamis `• N Pasang Terdeteksi` (merah lembut jika valid > 0).
  - Subteks: *"Mendukung 1–6 link produk per baris, dipisah koma setelah tanda `|`."* + chip format `Link TikTok | Link Produk 1, Link Produk 2`.
  - Editor teks bernomor baris di sisi kiri (`01`, `02`, `03`...) dengan font monospace (latar `#F7F5F4`).
  - Footer `Bersihkan` & `Isi Sampel Link`.
- `RandomWindowScheduleCard` (`Jadwal Acak Anti-Bot` • `Stratified Random Windowing` • `WIB Timezone`):
  - **Target Posting Harian**: Radio card `3 Video / Hari` (`Rekomendasi Aman`), `5 Video / Hari`, dan `Kustom Target` (input angka `N vid`).
  - **Rentang Jam Aktif**: Dua input berdampingan **`DARI JAM [09:00 AM]`** dan **`SAMPAI JAM [05:00 PM]`**.
  - **Info Banner Merah Lembut**: *"Waktu posting diacak hingga menit & detik tiap hari dengan cooldown minimum 45 menit antar posting untuk menghindari deteksi bot."*
- `SmartBatchCaptionCard` (`3 Caption & Hashtag`):
  - Input kata kunci/gaya bahasa global + tombol gelap `Generate Caption & Hashtag` (menampilkan contoh pratinjau; saat proses batch berjalan, backend otomatis membuat **caption & hashtag unik per video** sesuai produk masing-masing baris).
- CTA Bawah: `PROSES & BUAT ANTREAN MASAL` (menampilkan progress async per baris & tombol retry baris gagal).

### 2.5. `QueueScreen` ([`Antrean Page.svg`](Design%20Figma/Antrean%20Page.svg))
- Header `Manajemen Antrean` + `Total N Video` + chip filter perangkat (`HP Ini` / `Semua HP`).
- `LazyRow` tab filter pill (`Terjadwal`, `Diproses`, `Berhasil`, `Gagal`) lengkap dengan badge angka berwarna kontras.
- `LazyColumn` kartu video: thumbnail tercache lokal `84.dp x 104.dp` bersudut membulat `14.dp` dengan badge durasi gelap di pojok kanan bawah dan ikon play di kiri atas, judul max 2 baris, ikon jam + waktu WIB, pill status + badge target HP + pill jumlah produk, dan menu titik tiga (`⋮`: Jalankan Sekarang, Edit, Jadwalkan Ulang Acak, Retry, Hapus).
- `ExtendedFloatingActionButton` merah `#CD2F34` `+ Tambah Video` di kanan bawah (di atas floating bottom nav).
