# 08 — Ringkasan Sinkronisasi: Desain Figma (`.svg`) vs Spesifikasi Final (ShoFast)

Dokumen ini merangkum penyelarasan antara **4 desain Figma terbaru (`.svg`)** di [`Docs/Design Figma/`](Design%20Figma/) dengan **spesifikasi teknis final** pada [`01_PRD_AND_FEATURES.md`](01_PRD_AND_FEATURES.md) hingga [`09_IMPLEMENTATION_WORKFLOW.md`](09_IMPLEMENTATION_WORKFLOW.md).

---

## 1. Perubahan Besar yang Sudah Sinkron dengan Desain Figma & Keputusan Arsitektur Terbaru

| Area | Kondisi Desain Awal (v1) | Kondisi Desain & Arsitektur Final | Status |
|---|---|---|---|
| **Halaman & Tab Komisi** | Terdapat tab ke-4 **`Komisi`** + tombol **`Sinkron Shopee`** dan kartu **`Ringkasan Hari Ini`** di Home. | **Dihapus total.** Bottom Navigation Bar di [`Home Page.svg`](Design%20Figma/Home%20Page.svg), [`Studio Page.svg`](Design%20Figma/Studio%20Page.svg), [`Batch Page.svg`](Design%20Figma/Batch%20Page.svg), dan [`Antrean Page.svg`](Design%20Figma/Antrean%20Page.svg) kini berisi **3 tab (`Home`, `Studio`, `Antrean`)**. Pengecekan komisi dilakukan manual di aplikasi Shopee. | **Sinkron 100%** |
| **Palet Warna (`Docs/06`)** | `Docs/06` sempat memakai kode hex Tailwind generik (`#D92D20`, `#F8F7F6`, `#16A34A`, `#1A1A1A`). | Disinkronkan **100% ke hex aktual Figma `.svg`**: `#CD2F34` (merah utama), `#FDECEB`, `#FBF9F7` (kanvas), `#F4F1ED`/`#F7F5F4` (input), `#161719` (nav gelap), `#2E7D32`/`#E8F5E9` (hijau), `#1E2022`/`#686E74`. | **Sinkron 100%** |
| **Jadwal Batch Ingestion** | Preset jam statis (`11:00, 16:00, 20:00`) dan `Kustom Interval 120 m`. | Menggunakan **`Jadwal Acak Anti-Bot` (`Stratified Random Windowing`)** per perangkat target (`A53`/`A54`) dengan cooldown min. **45 menit**. | **Sinkron 100%** |
| **Input Multi-Produk di Batch** | Terlihat 1 produk/baris (`Link TikTok \| Link Produk Shopee`). | Mendukung **1–6 link produk per baris**, dipisah koma setelah tanda `\|`. | **Sinkron 100%** |
| **Database & Sinkronisasi** | Supabase BaaS (`supabase-kt`, Auth, Realtime, RLS). | Beralih ke **Managed PostgreSQL 16+ + FastAPI Single API (REST + SSE) + Android Room Offline Cache** dengan Device Token Pairing SHA-256 (tetap 1:1 dengan 4 layar Figma tanpa layar Login tambahan). | **Sinkron 100%** |

---

## 2. Penyesuaian Minor & Tambahan Kontrol yang Diterapkan Saat Coding UI

1. **Content Studio ([`Studio Page.svg`](Design%20Figma/Studio%20Page.svg)) — Subteks Toggle Posting Langsung**:
   - Di mockup tertulis *"Abaikan antrean & tembakkan API saat ini juga"*; di kode final diubah menjadi *"Abaikan antrean & jalankan Autopilot Shopee Video saat ini juga"*.
2. **Content Studio — Badge `KOMISI 15%` & Harga Coret**:
   - Metadata wajib yang dijamin aman adalah **Nama Produk, `shop_id`, dan `item_id`**. Badge persentase komisi dan harga coret bersifat **opsional** bila tersedia secara publik.
3. **Pemilih Target HP (Samsung A53 & A54 — 2 Akun Shopee Berbeda)**:
   - Menambahkan chip pemilih target HP ringkas di bagian atas `StudioScreen` & `BatchScreen` (default HP aktif) serta chip filter `HP Ini` / `Semua HP` di `QueueScreen`.
4. **Batch Ingestion ([`Batch Page.svg`](Design%20Figma/Batch%20Page.svg)) — Penomoran & Perilaku Caption**:
   - Label kartu diperbaiki menjadi **`3 Caption & Hashtag`**. Backend memproses batch secara async (`202 Accepted`) dan menghasilkan **caption & hashtag unik per video**.

---

## 3. Komponen Sistem & Overlay Tambahan (Di Luar Layar Utama Figma)

1. **Daily Phone Keyguard Flow + `WakeActivity` + Floating Overlay 10 Detik (`SYSTEM_ALERT_WINDOW`)**:
   - Jika Samsung A53/A54 terkunci PIN/Sidik Jari, tampilkan notifikasi buka kunci layar terlebih dahulu (`ACTION_USER_PRESENT`, grace window 10 menit), baru tampilkan Countdown Overlay 10 detik dengan tombol `[Tunda 5 Menit]`, `[Batal]` (**Auto-Reschedule ke slot acak berikutnya tanpa menghapus MP4 staging**), dan `[Jalan Sekarang]`.
2. **Mini Floating HUD Progress**: Indikator langkah `1/7`–`7/7` selama `ShoFastAccessibilityService` berjalan di `com.shopee.id` beserta tombol darurat `[STOP]`.
3. **Dialog Pemeriksaan 5 Izin + Samsung OneUI Health Checker (`Cek Izin >` di Home)**: Memeriksa Accessibility Service, Overlay, Exact Alarm, Battery Unrestricted (Deep Sleeping Apps), `POST_NOTIFICATIONS`, serta panduan *Allow Restricted Settings* Android 13+.
4. **Dialog Pairing Server & Identitas Perangkat (Ikon Avatar di Top Bar)**: Mengubah Base URL FastAPI (PC Lokal/Tailscale vs VPS Linux) & 256-bit Device Token secara terenkripsi via Android Keystore/Tink tanpa compile ulang APK.
5. **Mekanisme Belakang Layar Anti-Bot**: FFmpeg zero-drift + thumbnail lokal `/api/v1/thumbnails/{task_id}`, *Eager Pre-Download* ke *app-private staging*, **Just-in-Time MediaStore Publish (`IS_PENDING = 1 -> 0`) 3 detik sebelum buka Shopee**, auto-delete setelah `completed`, jeda acak `1.8–4.2s` + jitter `±12px`, `STATE_5` partial-failure (≥ 1 produk lanjut + warning, 0 abort), toggle auto-share sosmed `OFF`, serta instant abort jika muncul Captcha/Login.

---

## 4. Checklist Cepat Coding UI (`android/`)

- [ ] **Global Navigation**: `FloatingBottomNavBar` (`#161719`) hanya memiliki **3 tab** (`Home`, `Studio`, `Antrean`).
- [ ] **Color System**: `Color.kt` menggunakan 100% hex aktual Figma `.svg` (`#CD2F34`, `#FDECEB`, `#FBF9F7`, `#F4F1ED`, `#2E7D32`, `#1E2022`).
- [ ] **HomeScreen**: `AccessibilityStatusCard` (5-Permission OneUI), `NextScheduleCard`, `QuickActionsRow`, `RecentActivitySection` (tanpa kartu Komisi).
- [ ] **StudioScreen**: Chip Target HP (A53/A54), subteks toggle *Posting Langsung Sekarang* ke Autopilot Accessibility, thumbnail lokal, badge komisi opsional.
- [ ] **BatchScreen**: Chip Target HP, editor bernomor baris (`1–6 produk` dipisah koma), `RandomWindowScheduleCard`, label `3 Caption & Hashtag`, progress async + retry baris gagal.
- [ ] **QueueScreen**: Filter perangkat (`HP Ini`/`Semua HP`), 4 tab filter (`Terjadwal`, `Diproses`, `Berhasil`, `Gagal`), thumbnail lokal, aksi `⋮` + FAB `+ Tambah Video`.
