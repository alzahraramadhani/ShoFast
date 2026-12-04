# 08 — Ringkasan Sinkronisasi: Desain Figma (`.svg`) vs Spesifikasi Final (ShoFast)

Dokumen ini merangkum penyelarasan antara **4 desain Figma terbaru (`.svg`)** di [`Docs/Design Figma/`](file:///c:/ShoFast/Docs/Design%20Figma) dengan **spesifikasi teknis final** pada [`01_PRD_AND_FEATURES.md`](file:///c:/ShoFast/Docs/01_PRD_AND_FEATURES.md) hingga [`07_DEVELOPMENT_ROADMAP.md`](file:///c:/ShoFast/Docs/07_DEVELOPMENT_ROADMAP.md).

---

## 1. Perubahan Besar yang Sudah 100% Sinkron di Desain Figma Terbaru (`.svg`)

| Area | Kondisi Desain Awal (v1) | Kondisi Desain Figma Terbaru (`.svg`) | Status |
|---|---|---|---|
| **Halaman & Tab Komisi** | Terdapat tab ke-4 **`Komisi`** + tombol **`Sinkron Shopee`** dan kartu **`Ringkasan Hari Ini`** di Home. | **Dihapus total.** Bottom Navigation Bar di [`Home Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Home%20Page.svg), [`Studio Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Studio%20Page.svg), [`Batch Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.svg), dan [`Antrean Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Antrean%20Page.svg) kini berisi **3 tab (`Home`, `Studio`, `Antrean`)**. Pengecekan komisi dilakukan manual langsung di aplikasi Shopee agar akun 100% aman dari deteksi bot. | **Sinkron 100%** |
| **Jadwal Batch Ingestion** | Preset jam statis (`11:00, 16:00, 20:00`) dan `Kustom Interval 120 m`. | Diubah di [`Batch Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.svg) menjadi **`Jadwal Acak Anti-Bot` (`Stratified Random Windowing`)** dengan `Target Posting Harian` (`3`, `5`, `Kustom Target`) + `Rentang Jam Aktif` (`DARI JAM` – `SAMPAI JAM`) + keterangan cooldown min. **45 menit**. | **Sinkron 100%** |
| **Input Multi-Produk di Batch** | Terlihat 1 produk/baris (`Link TikTok \| Link Produk Shopee`). | Diperjelas di [`Batch Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.svg): *"Mendukung 1–6 link produk per baris, dipisah koma setelah tanda `|`"* (`Link TikTok | Link Produk 1, Link Produk 2`). | **Sinkron 100%** |

---

## 2. Penyesuaian Minor yang Masih Perlu Diterapkan Saat Coding UI

Beberapa detail kecil pada mockup `.svg` tetap mengikuti aturan teknis final saat diimplementasikan di Jetpack Compose:

1. **Content Studio ([`Studio Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Studio%20Page.svg)) — Subteks Toggle Posting Langsung**:
   - Di mockup masih tertulis *"Abaikan antrean & tembakkan API saat ini juga"*.
   - Di kode final diubah menjadi *"Abaikan antrean & jalankan Autopilot Shopee Video saat ini juga"*, karena upload dieksekusi oleh `ShoFastAccessibilityService` (bukan menembak API Shopee).
2. **Content Studio ([`Studio Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Studio%20Page.svg)) — Badge `KOMIS 15%` & Harga Coret**:
   - Metadata wajib yang dijamin aman adalah **Nama Produk, `shop_id`, dan `item_id`** (dari redirect URL kanonik & OpenGraph publik). Badge persentase komisi dan harga coret bersifat **opsional** bila tersedia secara publik.
3. **Batch Ingestion ([`Batch Page.svg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.svg)) — Perilaku Caption Batch**:
   - Kotak pratinjau caption di Batch menampilkan contoh hasil generasi, namun di backend setiap baris video otomatis dibuatkan **caption & hashtag yang UNIK** berdasarkan nama produk masing-masing baris agar tidak dianggap spam duplikat.

---

## 3. Komponen Sistem & Overlay Tambahan (Di Luar Layar Utama Figma)

1. **Floating Overlay Countdown 10 Detik (`SYSTEM_ALERT_WINDOW`) + `PowerManager.WakeLock`**: Membangunkan layar saat jadwal tiba dan memberi tombol `[Tunda 5 Menit]`, `[Batal]`, dan `[Jalan Sekarang]`.
2. **Mini Floating HUD Progress**: Indikator langkah `1/7`–`7/7` selama `ShoFastAccessibilityService` berjalan di `com.shopee.id` beserta tombol darurat `[STOP]`.
3. **Dialog Pemeriksaan 4 Izin (`Cek Izin >` di Home)**: Memeriksa Accessibility Service, Overlay, Exact Alarm, dan Ignore Battery Optimization.
4. **Pengaturan Server Backend (Ikon Avatar di Top Bar)**: Mengubah Base URL FastAPI (PC Lokal/Tailscale vs VPS Docker) & `X-API-Key` tanpa compile ulang APK.
5. **Mekanisme Belakang Layar Anti-Bot**: Pipeline FFmpeg anti-duplikat (`-map_metadata -1` + mutasi mikro SHA-256), auto-cleanup file MP4 setelah `completed`, trik `MediaStore` + `MediaScannerConnection` agar video berada di urutan #1 Galeri, jeda acak `1.8–4.2s` + jitter `±12px`, toggle auto-share sosmed `OFF`, serta auto-retry maks. 2x (stop otomatis jika muncul Captcha/Login).

---

## 4. Checklist Cepat Coding UI (`android/`)

- [ ] **Global Navigation**: Pastikan `FloatingBottomNavBar` hanya memiliki **3 tab** (`Home`, `Studio`, `Antrean`).
- [ ] **HomeScreen**: Implementasikan `AccessibilityStatusCard`, `NextScheduleCard`, `QuickActionsRow`, dan `RecentActivitySection` sesuai `Home Page.svg` (tanpa kartu Komisi).
- [ ] **StudioScreen**: Ubah subteks toggle *Posting Langsung Sekarang* ke Autopilot Accessibility; buat badge komisi/harga coret opsional.
- [ ] **BatchScreen**: Implementasikan editor bernomor baris (`1–6 produk` dipisah koma) dan `RandomWindowScheduleCard` (`Target Posting Harian` + `DARI JAM` / `SAMPAI JAM`).
- [ ] **QueueScreen**: Implementasikan 4 filter tab (`Terjadwal`, `Diproses`, `Berhasil`, `Gagal`), kartu antrean, dan FAB `+ Tambah Video`.
