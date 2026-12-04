# 08 — Ringkasan Perubahan: Desain Figma Awal vs Spesifikasi Final (ShoFast)

Dokumen ini merangkum seluruh perbedaan antara **5 layar desain visual awal di Figma** ([`Docs/Design Figma/`](file:///c:/ShoFast/Docs/Design%20Figma)) dengan **keputusan arsitektur, keamanan anti-bot, dan fungsionalitas final** yang tercantum di [`01_PRD_AND_FEATURES.md`](file:///c:/ShoFast/Docs/01_PRD_AND_FEATURES.md) hingga [`07_DEVELOPMENT_ROADMAP.md`](file:///c:/ShoFast/Docs/07_DEVELOPMENT_ROADMAP.md).

Gunakan dokumen ini sebagai referensi cepat saat mengimplementasikan UI Jetpack Compose dan Backend FastAPI agar tidak terjadi kebingungan ketika tampilan kode final sedikit menyesuaikan desain Figma.

---

## 1. Yang Tidak Sesuai / Diubah dari Desain Figma

| Halaman Figma | Tampilan di Desain Figma | Keputusan Baru (Spesifikasi Final) | Alasan Perubahan |
|---|---|---|---|
| **Komisi** ([`Komisi Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Komisi%20Page.jpg)) & **Home** ([`Home Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Home%20Page.jpg)) | Tombol **`Sinkron Shopee`** untuk menarik Estimasi Komisi, Total Klik, Pesanan Sah, dan CR% secara otomatis dari Shopee. | Diubah menjadi tombol **`Import CSV Shopee`** (berbasis file laporan `.csv` resmi Shopee Affiliate) + **Statistik Produktivitas Posting** (Video Tayang, Keranjang Tersemat, Tingkat Sukses %). | Mencegah deteksi bot Shopee (`af-ac-enc-dat`, `x-sap-ri`, TLS fingerprinting) yang berisiko menyebabkan Captcha berulang, logout paksa, atau pembatasan akun (`F01`/`D01`). Pengecekan komisi real-time dilakukan manual langsung di aplikasi Shopee. |
| **Batch Ingestion** ([`Batch Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.jpg)) — *Preset Jadwal* | Pilihan jam statis (`11:00, 16:00, & 20:00 WIB`), jeda interval tetap tiap 3 jam mulai `09:00 WIB`, dan `Kustom Interval` ritmis (`120 m` beruntun). | Diubah menjadi **Jadwal Acak Anti-Bot (*Stratified Random Windowing*)**: pilih target **`N` Video / Hari** (`3`, `5`, atau Kustom) + **Rentang Jam Aktif** (misal `09:00 – 17:00 WIB`). | Pola posting di jam/menit statis atau ritmis tiap hari mudah terdeteksi sebagai bot. Sistem kini mengacak menit & detik tiap hari di dalam rentang jam aktif dengan cooldown minimum **45 menit** antar posting. |
| **Batch Ingestion** ([`Batch Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Batch%20Page.jpg)) — *Link & Caption* | Format `Link TikTok \| Link Produk Shopee` (tampak 1 produk/baris) dan 1 kotak pratinjau caption. | Mendukung **1–6 link produk per baris** (dipisah koma setelah `\|`), serta AI otomatis menghasilkan **caption & hashtag UNIK untuk setiap baris video** berdasarkan nama produk masing-masing. | Menghindari duplikasi/spam caption antarvideo dalam 1 batch di mata algoritma Shopee Video. |
| **Content Studio** ([`Studio Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Studio%20Page.jpg)) — *Toggle Posting Langsung* | Subteks di desain: *"Abaikan antrean & tembakkan API saat ini juga"*. | Diubah maknanya & teksnya menjadi: **langsung jalankan `ShoFastAccessibilityService` Autopilot di aplikasi Shopee sekarang** (bukan menembak API Shopee). | Shopee tidak menyediakan Official Public API untuk upload Shopee Video & menyematkan keranjang affiliate. |
| **Content Studio** ([`Studio Page.jpg`](file:///c:/ShoFast/Docs/Design%20Figma/Studio%20Page.jpg)) — *Kartu Produk Affiliate* | Menampilkan badge **`KOMIS 15%`**, harga diskon (`Rp 49.000`), & harga coret (`Rp 99.000`) otomatis. | Metadata wajib yang dijamin aman adalah **Nama Produk, `shop_id`, dan `item_id`** (diambil dari redirect URL kanonik & OpenGraph publik). Harga dan persentase komisi bersifat **opsional** bila tersedia secara publik. | Menghindari scraping agresif ke endpoint internal Shopee yang berproteksi anti-bot. |

---

## 2. Yang Dihapus dari Desain / Rencana Awal

1. **Sinkronisasi Komisi Otomatis ke Aplikasi/API Shopee** — Baik melalui WebView Cookie/Session Sync maupun melalui scraping layar halaman Affiliate menggunakan `AccessibilityService`.
2. **Penjadwalan Jam Tetap & Interval Ritmis Beruntun** — Seperti jadwal statis di jam `11:00`, `16:00`, `20:00` atau posting beruntun tiap `120 menit` tanpa variasi acak.
3. **Satu Caption Seragam untuk Seluruh Video dalam Batch** — Digantikan oleh generasi caption unik per baris video (*Smart Per-Video AI Caption*).
4. **Konsep Upload via "Tembak API Shopee"** — Digantikan sepenuhnya oleh otomasi UI melalui `ShoFastAccessibilityService` pada aplikasi resmi `com.shopee.id`.

---

## 3. Yang Ditambahkan (Belum Terlihat di 5 Layar Figma)

### A. Tambahan pada Tampilan UI & Interaksi Android
1. **Pemilih Rentang Jam Aktif (`Dari Jam` – `Sampai Jam WIB`)** pada halaman Batch Ingestion (`BatchScreen`).
2. **Floating Overlay Countdown 10 Detik (`SYSTEM_ALERT_WINDOW`) + `PowerManager.WakeLock`**:
   - Membangunkan layar saat jadwal acak tiba (mode hybrid: aman untuk HP utama maupun HP khusus).
   - Menampilkan tombol **`[Tunda 5 Menit]`**, **`[Batal]`**, dan **`[Jalan Sekarang]`**.
3. **Mini Floating HUD Progress**: Overlay ringkas di sudut layar yang menampilkan langkah eksekusi (`1/7` s/d `7/7`) beserta tombol darurat **`[STOP]`**.
4. **Dialog / Layar Pemeriksaan 4 Izin** (dipicu tombol `Cek Izin >` di Home): Memeriksa izin **Accessibility Service**, **Overlay**, **Exact Alarm**, dan **Ignore Battery Optimization**.
5. **Pengaturan Server Backend & Preferensi Default** (diakses dari ikon Avatar di Top Bar): Mengatur Base URL FastAPI (PC Lokal/Tailscale vs VPS Docker), `X-API-Key`, serta rentang jam & kuota default.
6. **Empty State Import CSV + Kartu Produktivitas Autopilot** pada halaman Komisi & Home saat pengguna belum mengimpor file CSV resmi Shopee.

### B. Tambahan Mekanisme Sistem & Keamanan Anti-Bot (Belakang Layar)
1. **Pipeline Anti-Duplikat FFmpeg** (`app/services/ffmpeg_processor.py`): Menghapus seluruh metadata TikTok (`-map_metadata -1`) serta melakukan mutasi mikro imperceptible (crop/pad 1px, micro gamma/contrast/audio tempo, re-encode CRF) untuk menghasilkan SHA-256 hash & sidik jari visual yang 100% baru.
2. **Siklus Penyimpanan Sementara & *Auto-Cleanup***: Video MP4 hanya disimpan sementara di `/tmp/shofast_cache` server dan `Movies/ShoFast/` di HP, lalu otomatis dihapus segera setelah upload ke Shopee Video berhasil (`status = completed`), tanpa Cloud Object Storage permanen.
3. **Trik `MediaStore` + `MediaScannerConnection`**: Memperbarui timestamp file lokal sesaat sebelum Shopee dibuka agar video target selalu muncul di urutan **#1 paling atas** pada pemilih galeri Shopee Video.
4. **Pengaman Eksekusi `ShoFastAccessibilityService`**:
   - Jeda acak manusiawi (`1.8 – 4.2 detik`) dan ketukan koordinat ber-jitter (`±12px`).
   - Mempertahankan suara asli video dan memastikan toggle auto-share ke WhatsApp/Sosmed lain selalu **`OFF`**.
   - **Auto-Retry maksimal 2x** (jeda 5 menit + jitter acak) untuk gangguan transien, namun **langsung menghentikan otomasi & memberi notifikasi pengguna** apabila terdeteksi layar Captcha atau verifikasi login Shopee.

---

## 4. Checklist Penyesuaian Cepat Saat Mulai Coding UI (`android/`)

Saat menerjemahkan desain Figma ke komponen Jetpack Compose ([`06_UI_UX_DESIGN_SYSTEM.md`](file:///c:/ShoFast/Docs/06_UI_UX_DESIGN_SYSTEM.md)), pastikan 5 penyesuaian berikut langsung diterapkan:
- [ ] **HomeScreen**: Kartu ringkasan mendukung data CSV + fallback Statistik Produktivitas Posting; tombol `Cek Izin >` memeriksa 4 izin sistem.
- [ ] **StudioScreen**: Subteks toggle *Posting Langsung Sekarang* diubah dari *"tembakkan API"* menjadi *"langsung jalankan Autopilot Shopee Video"*; badge komisi/harga coret dibuat opsional.
- [ ] **BatchScreen**: Bagian *Preset Jadwal Otomatis* diganti menjadi *Jadwal Acak Anti-Bot* (`N Video/Hari` + `Dari Jam – Sampai Jam WIB`); format input mendukung multi-produk dipisah koma.
- [ ] **QueueScreen**: Mendukung status `Terjadwal` (mencakup `scheduled`, `downloading`, `ready`), `Diproses`, `Berhasil`, dan `Gagal` (beserta info `retry_count` & aksi *Coba Ulang*).
- [ ] **CommissionScreen**: Tombol **`Sinkron Shopee`** di kanan atas diganti menjadi **`Import CSV Shopee`** dengan *Empty State* panduan ekspor CSV resmi.
