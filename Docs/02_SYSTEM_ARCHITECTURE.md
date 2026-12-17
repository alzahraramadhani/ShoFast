# 02 — Arsitektur Sistem Hybrid & Siklus Hidup Data (ShoFast)

Dokumen ini menjelaskan arsitektur teknis **Hybrid** yang menghubungkan Aplikasi Android Native (Kotlin + Room Offline Cache), Backend Single API Pemrosesan Media & AI (Python FastAPI), dan Database **Managed PostgreSQL 16+**.

---

## 1. Diagram Arsitektur Keseluruhan

```mermaid
flowchart TB
    subgraph ANDROID["HP Android Samsung A53 & A54 (Kotlin + Compose)"]
        UI["UI Layer (Home, Studio, Batch, Antrean + Target HP)"]
        VM["ViewModels + Repository"]
        ROOM["Room SQLite Offline Cache + Local Random Rescheduler"]
        WORK["AlarmManager + WorkManager (Eager Pre-Download & Trigger)"]
        STAGING["App-Private Staging (getExternalFilesDir) + JIT MediaStore (T-3s)"]
        KEYGUARD["Keyguard Unlock Flow (ACTION_USER_PRESENT) + Floating Overlay"]
        ACC["ShoFastAccessibilityService (State Machine 1-7 + Humanizer)"]
        SHOPEE["Aplikasi Resmi Shopee (com.shopee.id - Bahasa Indonesia)"]
    end

    subgraph BACKEND["Backend Single API (Python FastAPI + Docker: PC Lokal -> VPS 24/7)"]
        API["FastAPI REST API + SSE Stream (/api/v1/events/stream)"]
        AUTH["Device Token SHA-256 Auth + Signed Media URLs"]
        VALIDATOR["url_validator.py (Allowlist + Anti-SSRF Redirect Guard)"]
        YTDLP["yt-dlp (TikTok No-Watermark + Local WebP Thumbnail)"]
        FFMPEG["FFmpeg (Metadata Strip, Zero-Drift Anti-Duplicate, Semaphore)"]
        PARSER["Shopee Link Resolver (SSRF-Safe Redirect & Slug Fallback)"]
        GEMINI["Google Gemini API (gemini-3.5-flash-lite) / Modular LLM"]
        SCHED["Per-Device Stratified Random Scheduler + Async Batch Worker"]
        TEMP["Temp Video & Thumb Cache (/tmp/shofast_cache)"]
    end

    DB[("Managed PostgreSQL 16+\n(Neon/Railway Prod; postgres:16-alpine Dev/CI)")]

    UI <--> VM
    VM <--> ROOM
    ROOM <-->|REST + SSE (Bearer Token)| API
    API --> AUTH --> DB
    WORK -->|Eager Pre-Download MP4 + Thumb| API
    WORK -->|Save to Staging| STAGING
    WORK -->|Alarm + Check Keyguard| KEYGUARD
    KEYGUARD -->|Publish T-3s & Start| ACC
    STAGING --> ACC
    ACC -->|Humanized Click & Type| SHOPEE
    ACC -->|Update Status & Delete Staging+MediaStore| ROOM

    API --> VALIDATOR --> YTDLP --> FFMPEG --> TEMP
    VALIDATOR --> PARSER
    API --> GEMINI
    API --> SCHED --> DB
```

---

## 2. Pembagian Tanggung Jawab Komponen

### 2.1. Backend Server (`Python FastAPI` — Single API)
Berjalan sebagai container Docker (tahap awal bulan 1–3 di **PC Windows lokal** via Wi-Fi/Tailscale, lalu pindah ke **VPS Linux 24/7** di bulan ke-3):
- **Keamanan & Autentikasi Single-API**: Menggantikan akses DB langsung dari klien; memverifikasi setiap perangkat (A53/A54) memakai **256-bit Device Token** (hanya hash SHA-256 disimpan di DB, diverifikasi dengan `hmac.compare_digest`) serta menerbitkan HMAC signed URL singkat untuk ExoPlayer/Coil.
- **Validasi URL Anti-SSRF (`url_validator.py`)**: Mengunci domain allowlist (`tiktok.com`, `vt.tiktok.com`, `vm.tiktok.com`, `shopee.co.id`, `s.shopee.co.id`, `shp.ee`) dan memblokir IP private/loopback/link-local (`169.254.169.254`) di setiap redirect hop.
- **Ekstraksi TikTok Tanpa Watermark & Thumbnail Lokal**: Menggunakan `yt-dlp` secara async (`--allowed-extractors tiktok --no-playlist --max-filesize`) untuk mengambil video bersih 1080p MP4 serta mengekstrak **thumbnail WebP/JPEG lokal (~25 KB)** agar preview di HP tidak pernah rusak akibat expiry URL CDN TikTok (1–6 jam).
- **Pipeline Anti-Duplikat FFmpeg (Zero-Drift)**: Menghapus seluruh EXIF/XMP/metadata (`-map_metadata -1`), memodifikasi sidik jari visual/audio tanpa mengubah kecepatan/durasi (`zero-drift audio EQ/volume jitter`), dibatasi oleh `MAX_CONCURRENT_FFMPEG` semaphore dan timeout keras agar bebas OOM.
- **Resolusi Link Produk Shopee Secara Aman**: Mengikuti redirect HTTP secara aman dan mengekstrak `shop_id`, `item_id`, serta nama produk dari HTML OpenGraph atau fallback slug URL tanpa mengakses private endpoint berproteksi anti-bot.
- **Generator AI Caption & Hashtag Unik**: Menggunakan `gemini-3.5-flash-lite` dengan `response_schema` JSON ketat dan sanitasi input terhadap *prompt injection*.
- **Algoritma Penjadwalan Acak Anti-Bot & Crash-Recoverable Batch**: Menghitung slot waktu acak terstratifikasi **per `target_device_id`** dan memproses batch masal secara asinkron (`202 Accepted`) dengan state per baris tersimpan di tabel `batch_job_items`.

### 2.2. Managed PostgreSQL 16+ & Sinkronisasi (Tanpa Supabase BaaS)
Menggantikan Supabase BaaS untuk mencegah *split-brain* 2 API, menghilangkan celah RLS publik, dan menjaga portabilitas jangka panjang (0 vendor lock-in):
- **Database Standar Industri**: Skema relasional 8 tabel dikelola melalui **SQLAlchemy 2.0 (async) + Alembic migrations**. Di produksi memakai **Managed PostgreSQL 16+** (seperti Neon atau Railway dengan `sslmode=require`, `pool_pre_ping=True`, `pool_recycle=300` agar tahan *cold start* scale-to-zero); di pengembangan lokal & CI memakai container `postgres:16-alpine`.
- **Sinkronisasi Real-Time & Offline-First**: Perubahan status dari FastAPI didorong ke Android lewat **Server-Sent Events (SSE)** (`/api/v1/events/stream`). Di HP, **Android Room (SQLite)** menyimpan salinan lokal antrean, produk, pengaturan perangkat, dan pending logs agar HP **tetap dapat mengeksekusi jadwal 3–5 hari penuh walau PC Windows lokal dimatikan**, lalu menyinkronkan hasilnya saat FastAPI kembali online.
- **Atomic Multi-Device Isolation**: Klaim antrean memakai `SELECT ... FOR UPDATE SKIP LOCKED` terfilter `target_device_id`, sehingga Samsung A53 dan A54 dengan 2 akun Shopee berbeda tidak pernah bertabrakan.

### 2.3. Aplikasi Android (`Kotlin + Jetpack Compose`)
- **UI & Manajemen Antrean**: Implementasi 1:1 terhadap 4 desain Figma (`.svg`) dengan kode hex warna terverifikasi dari file `.svg` asli, ditambah chip pemilih target HP (`A53`/`A54`) serta dialog Pairing Server & 5-Permission OneUI Checker.
- **Eager Pre-Downloader (`WorkManager`)**: Segera setelah antrean dibuat saat PC menyala, HP target langsung mengunduh MP4 (dengan verifikasi SHA-256) + thumbnail ke **app-private staging** (`getExternalFilesDir(DIRECTORY_MOVIES)`) dan mengirim `DELETE /api/v1/videos/cache/{task_id}`.
- **Just-in-Time MediaStore Publish + Exact Scheduler (`AlarmManager`)**: Membangunkan HP pada menit & detik acak, mengecek `KeyguardManager` untuk alur buka kunci HP harian (`ACTION_USER_PRESENT`), menampilkan Overlay Countdown 10 detik (dengan `[Batal]` = Auto-Reschedule lokal tanpa menghapus MP4), lalu memublikasikan MP4 dari staging ke public `MediaStore` (`IS_PENDING = 1 -> 0`) **3 detik sebelum membuka `com.shopee.id`**.
- **Accessibility Engine (`ShoFastAccessibilityService`)**: Menjalankan State Machine `STATE_1`–`STATE_7` berbahasa Indonesia dengan `Humanizer` (1.8–4.2s delay, `±12px` jitter), kebijakan partial-failure `STATE_5` (≥ 1 produk lanjut + warning; 0 produk batal), dan instant-abort bila muncul Captcha/Login.

---

## 3. Siklus Hidup File Video & Penyimpanan (Storage Lifecycle)

Penyimpanan Cloud permanen (S3/Object Storage) **tidak digunakan** untuk file MP4 guna menghemat biaya & storage. Alur lengkap file video dan ketahanannya saat PC lokal mati adalah sebagai berikut:

```mermaid
sequenceDiagram
    autonumber
    participant User as Pengguna (Android UI)
    participant API as FastAPI Server (PC/VPS)
    participant Cache as Server Temp Cache
    participant DB as Managed PostgreSQL
    participant Phone as HP Staging & Room DB
    participant Pub as Public MediaStore (T-3s)
    participant Shopee as App Shopee (com.shopee.id)

    User->>API: Kirim TikTok URL + Target HP (Studio / Batch 202)
    API->>API: url_validator + yt-dlp unduh No-Watermark + Thumb WebP
    API->>Cache: FFmpeg anti-duplikat -> output.mp4 + thumb.webp
    API->>DB: Simpan queue_item (status='scheduled', target_device_id)
    API-->>User: SSE / Poll update item masuk Antrean

    Note over User,Phone: Eager Pre-Download segera saat PC/VPS menyala
    Phone->>API: GET /api/v1/videos/download/{task_id} & /thumbnails/{task_id}
    Cache-->>Phone: Stream MP4 ke app-private staging (cek SHA-256)
    Phone->>API: DELETE /api/v1/videos/cache/{task_id} + Update status='ready'
    Phone->>Phone: Simpan jadwal + produk di Room DB & jadwalkan ExactAlarm

    Note over Phone,Shopee: PC Lokal boleh mati 3-5 hari! Saat jadwal acak tiba:
    Phone->>Phone: Cek Keyguard -> Tunggu Unlock (jika terkunci) -> Overlay 10d
    alt User tekan [Batal]
        Phone->>Phone: LocalRandomRescheduler geser ke slot berikutnya (MP4 TETAP ADA)
    else Hitungan mundur selesai
        Phone->>Pub: JIT Publish staging -> MediaStore (IS_PENDING=1->0) (T-3s)
        Phone->>Shopee: Accessibility Service buka Shopee Video & upload (State 1-7)
        Shopee-->>Phone: Upload & >=1 Keranjang Sukses!
        Phone->>Pub: Hapus MP4 MediaStore + Hapus file staging
        Phone->>Phone: Update Room status='completed' (sync ke FastAPI saat online)
    end
```

### Keunggulan Siklus Ini:
1. **Resilien Saat PC Lokal Mati 3–5 Hari**: Berkat *Eager Pre-Download* + Room Offline Cache + *LocalRandomRescheduler*, HP tetap memposting seluruh batch berhari-hari ke depan meski PC Windows dimatikan.
2. **Galeri HP Selalu Bersih & Dijamin Urutan #1**: Video masa depan tersimpan di sandbox aplikasi (`getExternalFilesDir`). Publikasi ke `MediaStore` baru dilakukan **3 detik sebelum Shopee dibuka** (`IS_PENDING = 1 -> 0`), sehingga video 100% muncul di posisi #1 paling atas Galeri Android 11–14 tanpa mengotori galeri harian pengguna.
3. **Cache Server Dinamis + Fallback Aman**: File di `/tmp/shofast_cache` memakai TTL dinamis `max(24 jam, scheduled_at + 6 jam)` namun langsung dihapus begitu HP mengonfirmasi `DELETE /api/v1/videos/cache/{task_id}`. Jika cache server terhapus sebelum HP sempat unduh, backend mendukung *lazy on-demand re-fetch* dari `tiktok_url`.

---

## 4. Topologi Deployment (Transisi Mulus Lokal PC → VPS 24/7)

1. **Tahap 1 — Bulan 1–3: Mode Lokal PC (Windows + Docker + Managed PostgreSQL)**:
   - Jalankan `docker compose up --build` di PC Windows (FastAPI + cache lokal, terhubung ke `DATABASE_URL` Managed PostgreSQL Neon/Railway — atau container `postgres:16-alpine` saat development offline).
   - Samsung A53 & A54 terhubung ke PC melalui **Wi-Fi Lokal** (`http://192.168.x.x:8000`) atau **Tailscale VPN**, diizinkan secara terkontrol di `network_security_config.xml` khusus IP LAN/Tailscale.
   - Base URL & Device Token dapat diubah langsung dari dialog **Pengaturan Server** di Android tanpa compile ulang APK.
2. **Tahap 2 — Bulan Ke-3+: Mode Produksi 24/7 (VPS Linux / Cloud)**:
   - Deploy `deploy/docker-compose.prod.yml` + **Caddy/Nginx HTTPS** ke VPS Linux dengan `DATABASE_URL` Managed PostgreSQL yang sama (atau instance Postgres VPS + cron `pg_dump` harian).
   - Aktifkan `YTDLP_PROXY` opsional di `.env` bila IP datacenter VPS dibatasi oleh TikTok, serta jadwalkan pembaruan rutin `yt-dlp`.
   - Di Samsung A53 & A54, cukup ganti Base URL di **Pengaturan Server** menjadi `https://api.domainmu.com` — nol perubahan kode, seluruh antrean & riwayat langsung tersambung.
