# 09 — Master Workflow Implementasi Bertahap, Collision Analysis & Security Audit (ShoFast)

Dokumen ini adalah **panduan eksekusi induk** untuk seluruh fase implementasi **ShoFast**. Setiap fitur dipecah menjadi **Micro-Steps atomik** yang dikelompokkan ke dalam **9 Fase Makro (Phase 0–8, total 40 Micro-Steps)**. Tidak ada satu pun micro-step yang boleh melewati tahap pengkodean tanpa melalui **Protokol Wajib 5-Gate** (Pre-Flight Collision Check → Atomic Implementation → Automated Verification → Full OWASP & Anti-Bot Security Audit → Conventional Commit & Push).

---

## 1. Ringkasan Keputusan Arsitektur Terkunci

Seluruh spesifikasi telah diselaraskan terhadap **9 keputusan arsitektur final** berikut:

| # | Aspek | Keputusan Final | Implikasi Teknis Utama |
|---|---|---|---|
| 1 | **Database & Backend** | **Hybrid**: Managed PostgreSQL (Neon/Railway) + FastAPI Single API (REST + SSE) + SQLAlchemy 2.0/Alembic + Android Room Offline Cache | Menghapus Supabase BaaS (`supabase-kt`, Supabase Auth/Realtime, RLS publik). SQLAlchemy wajib memakai `sslmode=require`, `pool_pre_ping=True`, `pool_recycle=300`. Pengembangan lokal & CI memakai container `postgres:16-alpine`. |
| 2 | **Skala Produk** | Personal/Internal (1–3 HP) dengan skema relasional bersih (`owners` & `devices`) | Menyiapkan isolasi `owner_id` & `target_device_id` sejak awal agar mudah diekspansi ke multi-user nanti tanpa over-engineering SaaS hari ini. |
| 3 | **Autentikasi** | **Device Pairing** via Dialog Pengaturan Server (Server URL + 256-bit revocable Device Token) | Menjaga 4 layar Figma 1:1 tanpa layar Login tambahan. Backend hanya menyimpan SHA-256 hash di `devices.token_hash` (`hmac.compare_digest`), Android mengenkripsi via Keystore/Tink, dan download/thumbnail memakai signed URL berumur pendek. |
| 4 | **Palet Warna UI** | **100% hex asli dari 4 file Figma `.svg`** | Token kanonik: `#CD2F34` (Red; `#D62828` aksen Batch), `#FDECEB` (RedSoft), `#FBF9F7` (Cream BG), `#FFFFFF` (Surface), `#F4F1ED`/`#F7F5F4` (Input BG), `#161719` (NavDarkPill), `#1E2022`/`#171717` (TextPrimary), `#686E74`/`#7A7F85`/`#9EA3A8` (TextSecondary/Muted), `#2E7D32` (StatusGreen), `#E8F5E9` (StatusGreenBg), `#E5E5E5`/`#EAEEF4` (Border). |
| 5 | **Hosting & Lifecycle Video** | 2–3 bulan awal di **PC Windows Lokal (Docker + Wi-Fi/Tailscale)**, lalu migrasi ke **VPS Linux 24/7**; **Hybrid Cache + Eager Pre-Download** | Android langsung mengunduh semua MP4 & thumbnail `ready` saat PC menyala ke *app-private staging* (`getExternalFilesDir`) + Room Offline DB + ExactAlarm, sehingga PC boleh dimatikan 3–5 hari tanpa gagal posting. MediaStore dipublikasikan **Just-in-Time (3 detik sebelum Shopee dibuka)** (`IS_PENDING = 1 -> 0`) dan langsung dihapus setelah `completed`. |
| 6 | **Perangkat & Bahasa Target** | **Samsung Galaxy A53 & A54** (OneUI, Android 13–15, HP harian ber-PIN/Sidik Jari), `com.shopee.id` **Bahasa Indonesia** | Wajib panduan Samsung OneUI (*Allow Restricted Settings* + *Battery Unrestricted* keluar dari Deep Sleeping Apps). Jika `isKeyguardLocked` saat alarm berbunyi, kirim notifikasi prioritas tinggi & tunggu `ACTION_USER_PRESENT` (grace window 10 menit) sebelum memunculkan Overlay 10 detik. |
| 7 | **Tombol `[Batal]` Overlay** | **Auto-Reschedule** ke slot acak berikutnya (hari ini/besok) | File MP4 di *app-private staging* **dipertahankan** (tidak dihapus). Perhitungan slot acak pengganti berjalan lokal di Android bila PC offline, lalu sinkron ke FastAPI saat online. Status `cancelled` hanya untuk pembatalan manual dari menu `⋮` di `QueueScreen`. |
| 8 | **Kegagalan Parsial `STATE_5`** | Lanjut posting selama **≥ 1 produk** berhasil disematkan + log `warning`; **batalkan upload jika 0 produk** berhasil | Mencegah penayangan video tanpa keranjang affiliate sekaligus tidak menggagalkan seluruh video akibat 1 dari 6 produk stok habis/non-affiliate. |
| 9 | **Topologi 2 HP (A53 & A54)** | **Beda akun Shopee Affiliate** (A53 = Akun 1, A54 = Akun 2) | `device_settings` (kuota harian, rentang jam, cooldown ≥ 45m), `scheduler.py`, `queue_items`, `batch_jobs`, dan `SELECT ... FOR UPDATE SKIP LOCKED` terisolasi per `target_device_id`. Studio & Batch menyediakan pemilih target HP (default HP aktif). |

```mermaid
flowchart LR
    subgraph ANDROID["Samsung A53 & A54 (Kotlin + Compose)"]
        UI["4 Layar Figma + Target HP Picker"]
        ROOM["Room Offline DB + Local Rescheduler"]
        STAGING["App-Private Staging (MP4 + Thumb)"]
        JIT["JIT MediaStore Publish (T-3s)"]
        ALARM["ExactAlarm + Keyguard Flow + Overlay"]
        ACC["Accessibility Engine (State 1-7)"]
    end

    subgraph BACKEND["FastAPI Single API (Docker PC -> VPS)"]
        AUTH["Device Token SHA-256 + Signed Media URL"]
        API["REST API + SSE Stream"]
        PIPE["url_validator + yt-dlp + FFmpeg + Thumb"]
        AI["Shopee Parser + gemini-3.5-flash-lite"]
        SCHED["Per-Device Stratified Scheduler"]
    end

    DB[("Managed PostgreSQL 16+\n(Local Docker PG in Dev/CI)")]

    UI <--> ROOM
    ROOM <-->|REST + SSE| API
    API --> AUTH
    API --> PIPE
    API --> AI
    API --> SCHED
    AUTH --> DB
    SCHED --> DB
    API --> DB
    PIPE -->|Eager Pre-Download| STAGING
    ALARM --> JIT
    STAGING --> JIT --> ACC
```

---

## 2. Protokol Wajib 5-Gate per Micro-Step

Setiap micro-step (`0.1` sampai `8.3`) **WAJIB** melewati lima gerbang berurutan ini sebelum dianggap selesai:

1. **Gate 1 — Pre-Flight Collision & Impact Check**
   - Identifikasi seluruh file yang disentuh, perubahan skema tabel/migrasi Alembic, perubahan kontrak OpenAPI/DTO, binding Hilt/Room, entri `AndroidManifest.xml`, atau transisi state machine.
   - Pastikan micro-step tidak mengubah kontrak yang sedang dipakai modul lain tanpa memperbarui konsumennya atau tanpa menjaga kompatibilitas mundur.
2. **Gate 2 — Atomic Implementation**
   - Implementasikan hanya 1 unit fitur terisolasi sesuai ruang lingkup micro-step tersebut (tanpa mencampur subsistem lain atau *scope creep*).
3. **Gate 3 — Automated Verification**
   - **Backend**: `ruff check`, `pytest` (termasuk uji migrasi & query terhadap `postgres:16-alpine`), dan `docker compose build` / health check.
   - **Android**: `JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"` lalu `./gradlew lintDebug testDebugUnitTest assembleDebug` tanpa error maupun peringatan lint fatal.
4. **Gate 4 — Full OWASP + Anti-Bot Security Audit**
   - Periksa seluruh item keamanan relevan (S1–S10: SSRF, CWE-22 path traversal, timing-safe auth, redaksi PII, enkripsi Keystore/Tink, secret scan isi file) **serta** 4 aturan anti-bot wajib di [`AGENTS.md`](../AGENTS.md) Bagian 3 (nol private API Shopee, nol scraping komisi, jadwal acak per-device cooldown ≥ 45m, `Humanizer` 1.8–4.2s + `±12px` jitter + instant stop Captcha/Login).
5. **Gate 5 — Atomic Conventional Commit & Push**
   - Jalankan `git status` dan `git diff` untuk memverifikasi tidak ada `.env`, secret, keystore, `.mp4`, atau `.csv` yang ikut ter-stage.
   - Commit sesuai pola Conventional Commits `<type>(<scope>): <subject>` yang lolos `.github/workflows/repo-guard.yml` dan `.git/hooks/commit-msg`, lalu pastikan sinkron ke `origin/main`.

---

## 3. Matriks Ketergantungan & Risiko Tabrakan Antar Modul

| Modul / Lapisan                               | Bergantung Pada                 | Kontrak Bersama Kritis                                                                             | Risiko Jika Dikerjakan Terbalik / Asal Gabung                                                                              |
| --------------------------------------------- | ------------------------------- | -------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- |
| **Spec & Kontrak (`0.1–0.3`)**                | Keputusan `/grill-me`           | OpenAPI JSON, enum DB, hex warna Figma, CI `postgres:16-alpine`                                    | Android DTO, SQLAlchemy model, dan UI theme akan saling bertabrakan dari hari pertama.                                     |
| **DB & Auth Middleware (`1.1–1.4`)**          | `0.2`, `0.3`                    | Skema Alembic `devices`, `device_settings`, `token_hash`, `MEDIA_SIGNING_SECRET`                   | Endpoint bisnis tidak punya isolasi `target_device_id`, rawan akses anonim & kebocoran data antar HP.                      |
| **Media, Validator, AI (`2.1–2.7`)**          | `1.1`, `1.3`                    | `url_validator`, `TEMP_VIDEO_DIR`, signature media URL, schema JSON Gemini                         | SSRF (`169.254.169.254`), path traversal CWE-22, FFmpeg OOM/A-V desync, atau thumbnail 403 kedaluwarsa.                    |
| **Scheduler & Batch (`3.1–3.4`)**             | `1.2`, `2.1–2.7`                | `generate_random_window_slots` per `target_device_id`, `batch_job_items`, `FOR UPDATE SKIP LOCKED` | Double-claim oleh A53 & A54, overshoot window/kuota, atau hilangnya progress batch saat container restart.                 |
| **Android Core & Room (`4.1–4.5`)**           | `0.2`, `1.4`, `3.2`             | Ktor DTO, Room schema v1, Keystore/Tink, `network_security_config.xml`, Figma tokens               | Cleartext LAN diblokir Android 14, token bocor di backup/DataStore polos, atau app gagal saat PC mati.                     |
| **Android 4 Layar UI (`5.1–5.5`)**            | `4.3–4.5`, `2.4–2.7`, `3.1–3.3` | ViewModel state, `TargetDevicePicker`, Media3 preview, local thumbnail                             | UI crash pada link batch tidak valid, edit post tidak membatalkan MP4 lama, atau warna meleset dari Figma.                 |
| **Staging, Alarm, Keyguard (`6.1–6.4`)**      | `4.3`, `4.5`, `5.5`             | `getExternalFilesDir` staging, JIT `MediaStore`, `ExactAlarm`, `ACTION_USER_PRESENT`               | Galeri penuh video masa depan, video gagal jadi #1 di Galeri Android 14, atau service crash di FGS Android 14.             |
| **Wake, Overlay & Accessibility (`7.1–7.5`)** | `6.1–6.4`, Live Node Inspector  | `WakeActivity`, `[Batal]` rescheduler, selector `com.shopee.id` ID, `STATE_1..7`                   | Klik buta saat layar ber-PIN, hapus MP4 padahal di-reschedule, salah klik toggle share sosmed, atau akun kena deteksi bot. |
| **Field Test & Release (`8.1–8.3`)**          | Semua fase sebelumnya           | Perangkat fisik Samsung A53 & A54, keystore release, VPS ops config                                | Debug APK rilis ke publik, aturan OneUI Deep Sleeping Apps membunuh alarm, atau `yt-dlp` gagal di VPS.                     |

---

## 4. Rincian Lengkap 9 Fase Makro & 40 Micro-Steps

### Phase 0 — Architecture Lock, Spec Reconciliation & CI Hardening (3 Micro-Steps)

- [x] **Micro-Step `0.1` — Rekonsiliasi Spesifikasi (`AGENTS.md`, `Docs/01–08`) & Pembuatan Master Workflow (`Docs/09`)**
  - **Tujuan & File Target**: Menyelaraskan seluruh dokumen terhadap 9 keputusan `/grill-me`, menutup temuan audit keamanan S1–S10, menyinkronkan warna Figma `.svg`, dan menulis [`Docs/09_IMPLEMENTATION_WORKFLOW.md`](./09_IMPLEMENTATION_WORKFLOW.md).
  - **Pre-Flight Collision Risk**: Kontradiksi antara aturan lama (`supabase-kt`, RLS, warna Tailwind `Docs/06`, `Movies/ShoFast/` langsung) vs desain terkunci.
  - **Verification Gate**: Script audit lintas dokumen memastikan `0` referensi aktif ke Supabase client (`supabase-kt`, `user_id IS NULL`) atau path absolut usang (`c:/ShoFast`), serta `100%` kecocokan hex Figma `.svg`.
  - **Security & Anti-Bot Audit Gate**: Memastikan S1–S10 dan larangan private API/scraping komisi Shopee tertulis tegas di semua dokumen terkait.
  - **Suggested Commit**: `docs(spec): align architecture to managed postgres and add granular workflow`

- [x] **Micro-Step `0.2` — Kunci Kontrak OpenAPI REST + SSE & Skema DDL Final**
  - **Tujuan & File Target**: Mengunci spesifikasi skema JSON request/response seluruh endpoint (`auth_devices`, `settings`, `tiktok`, `shopee`, `ai`, `queue/single`, `queue/batch`, `queue/claim-next`, `sync/offline-batch`, `videos/download`, `videos/cache`, `thumbnails`, `logs`, `events/stream` SSE) pada [`Docs/openapi.yaml`](./openapi.yaml) serta menyelaraskan skema 8 tabel PostgreSQL + *optimistic locking* (`version`, `claim_expires_at`, `cache_expires_at`, `client_event_id`) di [`Docs/03`](./03_DATABASE_SCHEMA.md) & [`Docs/04`](./04_BACKEND_API_SPEC.md).
  - **Pre-Flight Collision Risk**: Ketidakcocokan tipe field (UUID vs string, timestamp UTC vs ISO+07:00, enum `queue_status`) antara FastAPI Pydantic dengan Ktor/Room Kotlin nantinya.
  - **Verification Gate**: Validasi konsistensi nama kolom DB ↔ Pydantic schemas ↔ Android DTO spec 100% identik, validasi struktur `Docs/openapi.yaml` OpenAPI 3.1.0 tanpa dangling `$ref`.
  - **Security & Anti-Bot Audit Gate**: Pastikan tidak ada endpoint debug tanpa auth, semua endpoint media memakai signed token + validasi `task_id`, SSE auth header-only, dan tidak ada endpoint internal Shopee / komisi.
  - **Suggested Commit**: `docs(spec): lock openapi rest sse contract and final postgres schema`

- [x] **Micro-Step `0.3` — Hardening CI/CD Workflows & Verifikasi Toolchain Lokal**
  - **Tujuan & File Target**: Memperbarui [`.github/workflows/backend-ci.yml`](../.github/workflows/backend-ci.yml) (tambah service `postgres:16-alpine`, step migrasi Alembic, & hapus env dummy Supabase), [`.github/workflows/repo-guard.yml`](../.github/workflows/repo-guard.yml) (tambah pemindaian isi file untuk pola secret & validasi `Docs/openapi.yaml`), [`.github/workflows/release.yml`](../.github/workflows/release.yml) (perbaiki tag Docker SemVer pada `workflow_dispatch`), serta dokumentasikan setup JBR 17 + `ANDROID_HOME` + Docker Desktop lokal di [`CONTRIBUTING.md`](../CONTRIBUTING.md) & [`README.md`](../README.md).
  - **Pre-Flight Collision Risk**: `backend-ci.yml` belum punya folder `backend/` saat ini — gunakan guard kondisional aman untuk tahap transisi atau pastikan step `pytest` berjalan mulus saat `backend/` dibuat di Phase 1.
  - **Verification Gate**: `yaml.safe_load` lolos di seluruh `.github/workflows/*.yml`; test lokal `java -version` (JBR 17) & `docker info` sukses.
  - **Security & Anti-Bot Audit Gate**: S9 tertutup — secret scanner memeriksa *isi file* terlacak, bukan hanya nama file.
  - **Suggested Commit**: `ci(workflow): add postgres service and content secret scanning`

---

### Phase 1 — Backend Foundation, PostgreSQL & Security (4 Micro-Steps)

- [x] **Micro-Step `1.1` — Scaffold FastAPI, Config Managed PG, Non-Root Dockerfile & Compose**
  - **Tujuan & File Target**: Membuat `backend/app/main.py`, `backend/app/config.py`, `backend/app/errors.py`, `backend/app/logging_config.py`, `backend/app/db/session.py`, `backend/pyproject.toml`, `backend/requirements.txt` (versi ter-pin), `backend/.env.example`, `backend/Dockerfile` (user non-root `appuser` + `HEALTHCHECK`), `backend/docker-compose.yml` (FastAPI + `postgres:16-alpine` + named volumes + batas CPU/RAM), serta endpoint `/health`, `/health/ready`, dan unit tests awal (`backend/tests/test_health_and_config.py`).
  - **Pre-Flight Collision Risk**: Konflik port `8000`/`5432` lokal, missing binary `ffmpeg` di image Docker, atau koneksi DB putus pada Neon *scale-to-zero*.
  - **Verification Gate**: `docker compose up -d --build`, `GET /health` → `200 OK`, `GET /health/ready` memverifikasi query `SELECT 1` ke `postgres:16-alpine` dengan `pool_pre_ping=True`, `pool_recycle=300`.
  - **Security & Anti-Bot Audit Gate**: S8 tertutup (`Dockerfile` non-root, `.env` di `.gitignore`, tidak ada secret hardcoded di `docker-compose.yml`).
  - **Suggested Commit**: `build(backend): scaffold fastapi with non-root docker and postgres healthcheck`

- [x] **Micro-Step `1.2` — SQLAlchemy 2.0 Async Models & Migrasi Awal Alembic**
  - **Tujuan & File Target**: Membuat `backend/app/db/models.py` (8 tabel: `owners`, `devices`, `device_settings`, `batch_jobs`, `batch_job_items`, `queue_items`, `queue_item_products`, `automation_logs`), `backend/alembic.ini`, `backend/alembic/env.py`, dan migrasi awal `0001_initial_schema.py` + `backend/tests/test_migrations.py`, serta menyalin folder `alembic/` ke `backend/Dockerfile`.
  - **Pre-Flight Collision Risk**: Enum PostgreSQL (`queue_status`, `batch_status`, `batch_item_status`, `log_status`), `GENERATED ALWAYS AS IDENTITY` pada `sequence_number`, dan `UNIQUE (queue_item_id, sort_order)` bisa gagal saat `downgrade`/`upgrade` bila urutan drop tidak tepat.
  - **Verification Gate**: `alembic upgrade head`, `alembic downgrade base`, `alembic upgrade head` ulang di CI/lokal `postgres:16-alpine` + `pytest backend/tests/test_migrations.py` lolos 100%.
  - **Security & Anti-Bot Audit Gate**: S1 & S2 tertutup — nol policy `user_id IS NULL`; seluruh akses DB lewat FastAPI; cek indeks performa & constraint `CHECK (sort_order BETWEEN 1 AND 6)`.
  - **Suggested Commit**: `feat(db): add sqlalchemy models and initial alembic migration`

- [x] **Micro-Step `1.3` — Middleware Autentikasi Device Token, Signed Media URL & Rate Limiter**
  - **Tujuan & File Target**: Membuat `backend/app/middleware/auth.py`, `backend/app/services/media_signer.py`, `backend/app/middleware/security.py` (CORS allowlist terkonfigurasi, security headers, rate limit), dan `backend/tests/test_auth_security.py`.
  - **Pre-Flight Collision Risk**: `BaseHTTPMiddleware` FastAPI dapat mengganggu SSE streaming jika tidak hati-hati — gunakan dependency injection `Depends(get_current_device)` + pure ASGI headers middleware.
  - **Verification Gate**: `pytest backend/tests/test_auth_security.py` menguji token valid, token salah, token di-revoke (`is_active=false`), expired signed media URL, dan verifikasi `hmac.compare_digest`.
  - **Security & Anti-Bot Audit Gate**: S4 & S5 tertutup — token plaintext tidak pernah disimpan di DB (hanya SHA-256 hash), timing-safe verification, rate limit pada endpoint auth/pairing.
  - **Suggested Commit**: `feat(backend): add device token auth middleware and hmac media signer`

- [x] **Micro-Step `1.4` — Endpoints Device Management (A53/A54), Device Settings & Unread Logs**
  - **Tujuan & File Target**: Membuat `backend/app/models/schemas.py`, `backend/app/routers/auth_devices.py` (daftar/pairing/revoke perangkat A53 & A54), `backend/app/routers/settings.py` (GET/PUT `device_settings` per device + validasi feasibility), `backend/app/routers/logs.py` (list log, unread count, `POST /logs` idempoten ber-redaksi PII, `POST /logs/ack-read`), dan `backend/tests/test_devices_settings.py`.
  - **Pre-Flight Collision Risk**: Bootstrap perangkat pertama (`A53`) sebelum ada token di DB harus menggunakan `ADMIN_BOOTSTRAP_KEY` di `.env` (sekali pakai/header khusus pairing) agar tidak ada endpoint pendaftaran terbuka tanpa proteksi.
  - **Verification Gate**: `pytest` memverifikasi A53 & A54 masing-masing menerima token unik, punya `device_settings` independen, dan `ack-read` hanya menandai log milik device terkait.
  - **Security & Anti-Bot Audit Gate**: Device A53 tidak boleh memodifikasi setting A54 secara tidak sah tanpa izin owner/scope; `min_cooldown_minutes >= 45` tervalidasi ketat di Pydantic & DB.
  - **Suggested Commit**: `feat(backend): add device pairing settings and unread logs endpoints`

---

### Phase 2 — Isolated Backend Media, Parser & AI Services (7 Micro-Steps)

- [x] **Micro-Step `2.1` — `url_validator.py` (Allowlist Domain & Proteksi SSRF Lintas Redirect)**
  - **Tujuan & File Target**: Membuat `backend/app/services/url_validator.py` dan `backend/tests/test_url_validator.py`.
  - **Pre-Flight Collision Risk**: DNS rebinding atau redirect berantai (`s.shopee.co.id` → `http://127.0.0.1` / `169.254.169.254` / `::1` / IP RFC1918) jika `httpx` mengikuti redirect otomatis tanpa hook pemeriksaan per hop.
  - **Verification Gate**: Adversarial `pytest` menguji `127.0.0.1`, `10.0.0.1`, `169.254.169.254`, `[::1]`, `file://`, `ftp://`, URL userinfo `https://tiktok.com@evil.com`, dan redirect ke IP internal — 100% ditolak.
  - **Security & Anti-Bot Audit Gate**: S3 tertutup total sebelum `yt-dlp` dan `shopee_parser` ditulis.
  - **Suggested Commit**: `feat(backend): add ssrf-safe url allowlist and redirect validator`

- [x] **Micro-Step `2.2` — `tiktok_downloader.py` (Async `yt-dlp` Wrapper & Deteksi Duplikat)**
  - **Tujuan & File Target**: Menambahkan `yt-dlp==2026.11.23` ke `backend/requirements.txt`, membuat `backend/app/services/tiktok_downloader.py`, `backend/app/routers/tiktok.py` (`POST /api/v1/tiktok/fetch`), skema `TikTokFetchRequest`/`TikTokFetchResponse`, dan `backend/tests/test_tiktok_downloader.py`.
  - **Pre-Flight Collision Risk**: `yt-dlp` bisa memblokir event loop jika dijalankan sinkron, mengunduh playlist raksasa, atau memakan disk tak terbatas; IP VPS di bulan ke-3 butuh opsi `YTDLP_PROXY`.
  - **Verification Gate**: Unit test (mocked `yt-dlp` CLI + error paths) memverifikasi argumen `--allowed-extractors tiktok --no-playlist --max-filesize`, timeout, dan flag warning duplikat jika `tiktok_video_id` sudah pernah diunggah di `target_device_id` yang sama.
  - **Security & Anti-Bot Audit Gate**: S3 & S6 — validasi via `url_validator.py` sebelum spawn subprocess tanpa `shell=True`.
  - **Suggested Commit**: `feat(tiktok): add async yt-dlp downloader with duplicate check`

- [x] **Micro-Step `2.3` — `ffmpeg_processor.py` (Anti-Duplikat Zero-Drift + Concurrency Guard)**
  - **Tujuan & File Target**: Membuat `backend/app/services/ffmpeg_processor.py`, mengintegrasikannya ke `backend/app/routers/tiktok.py`, dan menambahkan unit + live synthetic-video tests di `backend/tests/test_ffmpeg_processor.py`.
  - **Pre-Flight Collision Risk**: Desinkronisasi A/V akibat `atempo`, crash saat video tanpa stream audio (`-map 0:a:0?`), warna pudar pada video HDR 10-bit, serta OOM jika >1–2 proses FFmpeg jalan serentak.
  - **Verification Gate**: `pytest` menghasilkan MP4 sintetis lewat `ffmpeg`, menjalankan `process_anti_duplicate`, lalu memverifikasi via `ffprobe`: metadata TikTok/komentar hilang, hash SHA-256 berubah setiap kali dijalankan, durasi audio & video identik (zero drift), video tanpa audio tetap sukses, dan timeout/semaphore bekerja.
  - **Security & Anti-Bot Audit Gate**: Subprocess wajib `asyncio.create_subprocess_exec` (tanpa shell), validasi path input/output, dan batas durasi/ukuran video.
  - **Suggested Commit**: `feat(ffmpeg): add zero-drift anti-duplicate pipeline with semaphore`

- [x] **Micro-Step `2.4` — Ekstraktor & Cache Thumbnail Lokal (Anti-Expiry `tiktokcdn.com`)**
  - **Tujuan & File Target**: Menambah ekstraksi frame WebP/JPEG (~25 KB) pada `backend/app/services/ffmpeg_processor.py` + `backend/app/routers/tiktok.py`, endpoint `GET /api/v1/thumbnails/{task_id}` di `backend/app/routers/media.py`, dan unit + live tests di `backend/tests/test_thumbnails.py`.
  - **Pre-Flight Collision Risk**: Menyimpan URL CDN TikTok mentah membuat thumbnail gagal dimuat (`403`) beberapa jam kemudian pada `QueueScreen` & `HomeScreen`.
  - **Verification Gate**: `pytest` memastikan setiap fetch TikTok menghasilkan file thumbnail lokal, `GET /api/v1/thumbnails/{task_id}` mengembalikan `image/webp`/`image/jpeg` dengan `Cache-Control`, dan `task_id` invalid ditolak.
  - **Security & Anti-Bot Audit Gate**: S4 tertutup — `task_id` tervalidasi regex `^[a-zA-Z0-9_-]{16,64}$` + `Path.resolve().is_relative_to(...)` + auth/signed URL.
  - **Suggested Commit**: `feat(backend): add local thumbnail extraction and signed serving endpoint`

- [x] **Micro-Step `2.5` — Streaming Video HTTP Range, Cache Delete & Dynamic TTL**
  - **Tujuan & File Target**: Melengkapi `backend/app/routers/media.py` (`GET /api/v1/videos/download/{task_id}`, `DELETE /api/v1/videos/cache/{task_id}`), background TTL cleanup task (`max(24h, scheduled_at + 6h)`), plus mekanisme lazy re-fetch jika file cache terhapus sebelum diunduh HP, dan `backend/tests/test_media_streaming.py`.
  - **Pre-Flight Collision Risk**: CWE-22 path traversal lewat `task_id`, ExoPlayer memutar URL tanpa mengirim header `Authorization`, atau cache terhapus sebelum HP sempat pre-download.
  - **Verification Gate**: `pytest` menguji `Range: bytes=0-1023` (`206 Partial Content`), path traversal `../../etc/passwd` ditolak (`400`/`404`), signed URL expired ditolak (`401`/`403`), dan `DELETE /videos/cache/{task_id}` menghapus MP4 namun tetap menjaga thumbnail bila masih terjadwal.
  - **Security & Anti-Bot Audit Gate**: S4 tertutup 100%; `task_id` memakai minimal 128-bit acak (`uuid4().hex`).
  - **Suggested Commit**: `feat(backend): add range video streaming cache delete and ttl cleanup`

- [x] **Micro-Step `2.6` — `shopee_parser.py` (Safe Redirect Resolver & Slug Fallback)**
  - **Tujuan & File Target**: Membuat `backend/app/services/shopee_parser.py`, `backend/app/routers/shopee.py` (`POST /api/v1/shopee/resolve-product`), dan `backend/tests/test_shopee_parser.py`.
  - **Pre-Flight Collision Risk**: HTTP 403 dari Cloudflare/Shopee pada IP tertentu tidak boleh membuat endpoint crash; format shortlink `s.shopee.co.id`/`shp.ee` maupun URL panjang `-i.{shop_id}.{item_id}` harus tertangani.
  - **Verification Gate**: `pytest` menguji URL kanonik, shortlink mock redirect, dan simulasi respons `403 Forbidden` (verifikasi fallback ekstraksi `product_name`, `shop_id`, `item_id` dari slug URL tetap sukses `200 OK`).
  - **Security & Anti-Bot Audit Gate**: Audit tegas aturan `AGENTS.md` Bagian 3 — nol cookie session, nol header spoofing/bypass anti-bot Shopee, nol private API endpoint; semua redirect melewati `url_validator.py`.
  - **Suggested Commit**: `feat(shopee): add ssrf-safe product url resolver with slug fallback`

- [x] **Micro-Step `2.7` — `ai_caption.py` (`gemini-3.5-flash-lite`, Modular Provider & Schema Lock)**
  - **Tujuan & File Target**: Membuat `backend/app/services/ai_caption.py`, `backend/app/routers/ai.py` (`POST /api/v1/ai/generate-caption`), dan `backend/tests/test_ai_caption.py`.
  - **Pre-Flight Collision Risk**: Judul TikTok / nama produk mengandung teks instruksi berbahaya (*prompt injection*) atau karakter panjang yang memecah JSON output.
  - **Verification Gate**: `pytest` (dengan mock Gemini SDK) memverifikasi batas panjang input (`keywords`, `video_title`, `product_names`), strict JSON `response_schema` (`caption_text`, `hashtags` list `3..8`), dan fallback rapi saat rate-limit/timeout API Gemini.
  - **Security & Anti-Bot Audit Gate**: S6 tertutup — sanitasi teks input sebagai data terkurung, non-disclosure `GEMINI_API_KEY` di log error.
  - **Suggested Commit**: `feat(ai): add modular gemini caption generator with strict schema`

---

### Phase 3 — Backend Scheduler & Queue/Batch Orchestration (4 Micro-Steps)

- [x] **Micro-Step `3.1` — `scheduler.py` (Per-Device Stratified Random Windowing Hardened)**
  - **Tujuan & File Target**: Membuat `backend/app/services/scheduler.py` dan `backend/tests/test_scheduler.py`.
  - **Pre-Flight Collision Risk**: Pembagian nol (`daily_quota <= 0`), window lebih sempit dari `(daily_quota - 1) * min_cooldown_minutes`, melebihi kuota hari yang sudah terisi slot lama, overshoot batas `window_end`, naive datetime tanpa `Asia/Jakarta`, atau infinite loop.
  - **Verification Gate**: `pytest` komprehensif: distribusi acak dalam `[window_start, window_end]` WIB, cooldown `>= 45m`, menghormati slot existing di `target_device_id` yang sama, spill-over multi-hari tanpa melebihi kuota harian, validasi `ValueError` pada parameter tidak layak, dan circuit breaker max 365 hari.
  - **Security & Anti-Bot Audit Gate**: Aturan Anti-Bot #3 (`AGENTS.md`) terverifikasi — slot selalu acak sampai menit & detik dan independen antara A53 vs A54.
  - **Suggested Commit**: `feat(scheduler): add hardened per-device stratified random scheduler`

- [x] **Micro-Step `3.2` — Single Queue CRUD, Atomic Device Claim & WIB Analytics**
  - **Tujuan & File Target**: Membuat `backend/app/routers/queue.py` (`POST /api/v1/queue/single`, `GET /api/v1/queue`, `PATCH /api/v1/queue/{id}`, `POST /api/v1/queue/{id}/reschedule`, `POST /api/v1/queue/{id}/retry`, `DELETE /api/v1/queue/{id}`, `POST /api/v1/queue/claim-next`, `PATCH /api/v1/queue/{id}/status`, `GET /api/v1/analytics/today`), `backend/app/routers/events.py` (SSE), dan `backend/tests/test_queue_crud.py`.
  - **Pre-Flight Collision Risk**: Konflik klaim antara A53 dan A54, produk > 6 tidak ditolak, edit `scheduled_at`/`tiktok_url` tidak memperbarui status MP4, atau bug timezone `00:00–06:59 WIB` pada analitik harian.
  - **Verification Gate**: `pytest` terhadap PostgreSQL memverifikasi CRUD, batas 1–6 produk, `SELECT ... FOR UPDATE SKIP LOCKED` terisolasi per `target_device_id`, `cancelled` & `reschedule`, dan hitungan analitik akurat pada `23:55` & `00:05 WIB`.
  - **Security & Anti-Bot Audit Gate**: S2 tertutup (analitik query di service layer terautentikasi, tanpa RLS bypass); device token hanya bisa klaim/update antrean milik `target_device_id`-nya (atau eksplisit authorized owner action untuk manajemen silang A53/A54).
  - **Suggested Commit**: `feat(backend): add single queue crud atomic claim sse and wib analytics`

- [x] **Micro-Step `3.3` — Crash-Recoverable Async Batch Ingestion (`202 Accepted` + `batch_job_items`)**
  - **Tujuan & File Target**: Membuat `backend/app/services/batch_worker.py`, endpoint `POST /api/v1/queue/batch` (`202 Accepted`), `GET /api/v1/queue/batch/{batch_id}`, `POST /api/v1/queue/batch/{batch_id}/retry-failed`, dan `backend/tests/test_batch_worker.py`.
  - **Pre-Flight Collision Risk**: Request HTTP timeout saat memproses 30–50 video secara sinkron; hilangnya state batch bila container restart; atau caption duplikat antarpengunggahan batch.
  - **Verification Gate**: `pytest` memverifikasi pembatasan maks 50 baris, validasi 1–6 produk/baris, isolasi error (1 baris rusak tidak menggagalkan baris lain), pemulihan item `processing` yang menggantung saat startup, generasi caption unik per baris, serta retry baris yang gagal.
  - **Security & Anti-Bot Audit Gate**: Setiap baris wajib melewati `url_validator.py` (SSRF), bounded concurrency (`semaphore`), dan emit event SSE tanpa membocorkan stacktrace mentah.
  - **Suggested Commit**: `feat(backend): add crash-recoverable async batch ingestion worker`

- [x] **Micro-Step `3.4` — Backend E2E Integration Test & Audit Keamanan Docker Penuh**
  - **Tujuan & File Target**: Membuat `backend/tests/test_e2e_flow.py`, menjalankan `ruff check backend/`, `pytest backend/tests/`, dan build + run `docker compose` penuh (FastAPI + PostgreSQL 16).
  - **Pre-Flight Collision Risk**: Regresi tersembunyi antar router, kebocoran file sementara, atau ketidaksesuaian konfigurasi `.env.example` dengan `config.py`.
  - **Verification Gate**: Seluruh suite `pytest` & `ruff check` hijau 100%, container sehat (`healthy`), dan skenario Studio + Batch + Download + Delete Cache lulus end-to-end.
  - **Security & Anti-Bot Audit Gate**: Audit menyeluruh S1–S4, S6, S8 + verifikasi `docker exec` berjalan sebagai non-root user.
  - **Suggested Commit**: `test(backend): add end-to-end integration tests and security verification`

---

### Phase 4 — Android Core Foundation, Security & Offline Data Layer (5 Micro-Steps)

- [x] **Micro-Step `4.1` — Scaffold Proyek Android (Gradle KTS, Compose, Hilt, Ktor, Room, Media3)**
  - **Tujuan & File Target**: Membuat `android/build.gradle.kts`, `android/settings.gradle.kts`, `android/gradle/libs.versions.toml`, `android/app/build.gradle.kts` (JDK 17, `minSdk 26`, `targetSdk 34`, tanpa `supabase-kt`), `ShoFastApplication.kt` (`@HiltAndroidApp`), `MainActivity.kt`, dan verifikasi [`.github/workflows/android-ci.yml`](../.github/workflows/android-ci.yml).
  - **Pre-Flight Collision Risk**: Ketidakcocokan versi Kotlin/KSP/Hilt/Compose Compiler atau pemakaian JDK 22 lokal alih-alih Android Studio JBR 17.
  - **Verification Gate**: `./gradlew lintDebug testDebugUnitTest assembleDebug` sukses dengan `JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"`.
  - **Security & Anti-Bot Audit Gate**: Pastikan R8/ProGuard config disiapkan, `local.properties` tetap di `.gitignore`, dan tidak ada permission berbahaya berlebih.
  - **Suggested Commit**: `build(android): scaffold compose hilt ktor room project with jdk 17`

- [x] **Micro-Step `4.2` — Baseline Keamanan Android (`network_security_config`, Keystore/Tink, `allowBackup=false`)**
  - **Tujuan & File Target**: Membuat `android/app/src/main/res/xml/network_security_config.xml`, `SecurePrefsManager.kt` (Android Keystore/Tink `EncryptedSharedPreferences`/DataStore untuk Server URL, Device ID, Device Token), konfigurasi `AndroidManifest.xml` (`android:allowBackup="false"`), dan unit tests.
  - **Pre-Flight Collision Risk**: `targetSdk 34` memblokir HTTP cleartext ke IP PC lokal (`192.168.x.x` / Tailscale) bila `network_security_config.xml` tidak mengizinkan cleartext khusus lokal/RFC1918 saat development/PC-lokal.
  - **Verification Gate**: `./gradlew testDebugUnitTest assembleDebug` + test penolakan URL non-HTTPS untuk domain publik non-LAN jika mode produksi aktif.
  - **Security & Anti-Bot Audit Gate**: S5 tertutup — `allowBackup="false"`, token tidak disimpan dalam teks polos, dan tidak pernah dicetak di `Logcat`.
  - **Suggested Commit**: `feat(android): add keystore encrypted storage and network security config`

- [x] **Micro-Step `4.3` — Ktor Client (REST + SSE), Room Offline Database & Local Random Rescheduler**
  - **Tujuan & File Target**: Membuat `ShoFastApiClient.kt` (Auth `Bearer`, SSE listener dengan auto-reconnect), `ShoFastDatabase.kt` + DAO (`QueueEntity`, `ProductEntity`, `DeviceSettingsEntity`, `LogEntity`, `PendingSyncEntity`), `ShoFastRepository.kt`, dan `LocalRandomRescheduler.kt` (unit test Kotlin untuk tombol `[Batal]` offline).
  - **Pre-Flight Collision Risk**: PC lokal bisa mati 3–5 hari; seluruh data antrean aktif, produk, dan setting HP wajib terbaca 100% dari Room tanpa internet/PC, serta `PendingSyncEntity` harus idempotent saat sinkron ulang.
  - **Verification Gate**: Unit test Room DAO, sinkronisasi konflik status (mis. selesai offline lalu PC hidup), dan `LocalRandomReschedulerTest` (slot valid di WIB + cooldown ≥ 45m).
  - **Security & Anti-Bot Audit Gate**: S5 + Anti-Bot #3 — rescheduler lokal juga wajib pakai `SecureRandom` dan cooldown ≥ 45 menit.
  - **Suggested Commit**: `feat(android): add ktor sse client room offline cache and local rescheduler`

- [x] **Micro-Step `4.4` — Design System 100% Figma `.svg` (`Color`, `Type`, `Shape`) & App Shell (3-Tab)**
  - **Tujuan & File Target**: Membuat `ui/theme/Color.kt` (`#CD2F34`, `#FDECEB`, `#FBF9F7`, `#F4F1ED`, `#161719`, `#2E7D32`, `#E8F5E9`, `#1E2022`, `#686E74`, dll.), `Type.kt` (Plus Jakarta Sans di `res/font/`), `Shape.kt`, komponen shared (`ShoFastTopBar` + unread bell dot, `FloatingBottomNavBar` 3 tab: `Home`, `Studio`, `Antrean`), dan `ShoFastNavHost.kt`.
  - **Pre-Flight Collision Risk**: Perbedaan warna dengan Figma `.svg` atau munculnya tab ke-4 (`Komisi`, dilarang `AGENTS.md`).
  - **Verification Gate**: Compose Preview + `./gradlew lintDebug assembleDebug` hijau; verifikasi kode hex di `Color.kt` 100% cocok dengan [`Docs/06`](./06_UI_UX_DESIGN_SYSTEM.md).
  - **Security & Anti-Bot Audit Gate**: Pastikan tidak ada UI tab/tombol komisi Shopee yang melanggar aturan anti-bot.
  - **Suggested Commit**: `feat(ui): implement exact figma design system and 3-tab app shell`

- [x] **Micro-Step `4.5` — Dialog Pairing Server & 5-Permission + Samsung OneUI Health Checker**
  - **Tujuan & File Target**: Membuat `ServerPairingDialog.kt` (input URL PC/VPS + Device Token + Test Koneksi + tampilkan label perangkat A53/A54), `PermissionCheckerDialog.kt` (5 izin: Accessibility, Overlay `SYSTEM_ALERT_WINDOW`, Exact Alarm `SCHEDULE_EXACT_ALARM`, Battery Unrestricted / Deep Sleeping Apps, `POST_NOTIFICATIONS` + panduan *Allow Restricted Settings* OneUI Android 13+), serta helper status permission.
  - **Pre-Flight Collision Risk**: Sideload APK di Samsung A53/A54 Android 13–15 otomatis terblokir mengaktifkan Accessibility Service sebelum user membuka *App Info -> ⋮ -> Allow restricted settings*.
  - **Verification Gate**: Unit test evaluator status 5 izin + `./gradlew assembleDebug` + cek navigasi deep-link ke Settings Android masing-masing izin.
  - **Security & Anti-Bot Audit Gate**: Validasi format URL server sebelum disimpan; tampilkan peringatan aman bila URL bukan HTTPS dan bukan IP LAN/Tailscale.
  - **Suggested Commit**: `feat(ui): add server pairing dialog and 5-permission oneui checker`

---

### Phase 5 — Android UI Screens (5 Micro-Steps)

- [x] **Micro-Step `5.1` — `HomeScreen` (Banner Live, Next Schedule `Video #N`, Quick Actions & Logs)**
  - **Tujuan & File Target**: Membuat `HomeViewModel.kt`, `HomeScreen.kt`, dan modal `AllLogsSheet.kt` (dengan ack `is_read` notifikasi lonceng).
  - **Pre-Flight Collision Risk**: Status `AccessibilityService` harus ter-update otomatis via `LifecycleEventEffect(ON_RESUME)` saat user kembali dari Android Settings; tombol `Jalankan Manual` tidak boleh crash bila MP4 belum selesai diunduh.
  - **Verification Gate**: Unit test `HomeViewModel` (state offline Room, countdown timer, unread error badge) + Compose Preview + `./gradlew testDebugUnitTest assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: `debug_node_dump` di sheet log harus tampil ter-redaksi (tidak ada nomor HP/email/saldo).
  - **Suggested Commit**: `feat(ui): implement homescreen with live permission status and logs`

- [x] **Micro-Step `5.2` — `StudioScreen` Part A (Fetch TikTok, Clean HD Card, Media3 Preview & AI Caption)**
  - **Tujuan & File Target**: Membuat `StudioViewModel.kt`, `StudioScreen.kt` (Langkah 1–2), dan `VideoPreviewModal.kt` (Media3 ExoPlayer memakai signed URL + local thumbnail fallback).
  - **Pre-Flight Collision Risk**: ExoPlayer melepaskan surface/codec leak jika tidak di-`release()` pada `DisposableEffect`; clipboard paste yang kosong harus ditangani tanpa crash.
  - **Verification Gate**: Unit test state fetch TikTok + generate caption + edit hashtag chips + `./gradlew lintDebug assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Validasi klien ringan URL TikTok sebelum kirim ke backend; ExoPlayer hanya stream signed URL terotorisasi.
  - **Suggested Commit**: `feat(ui): implement studio part a tiktok fetch media3 preview and ai caption`

- [x] **Micro-Step `5.3` — `StudioScreen` Part B (Target HP A53/A54, 1–6 Produk, Jadwal WIB & Edit Mode)**
  - **Tujuan & File Target**: Melengkapi `StudioScreen.kt` & `StudioViewModel.kt` (Langkah 3–4: selector Target HP A53/A54, `AddProductBottomSheet` maks 6 produk, WIB DateTimePicker, toggle `Posting Langsung Sekarang` dengan subteks Autopilot Accessibility, Create/Edit mode).
  - **Pre-Flight Collision Risk**: Edit post yang sudah punya file staging/alarm lama wajib membatalkan alarm lama dan mengganti/menghapus MP4 staging lama jika URL video berubah; batas 6 produk harus terkunci di UI.
  - **Verification Gate**: Unit test batas 1–6 produk, Edit Mode update, dan alur *Posting Langsung* + `./gradlew testDebugUnitTest assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Subteks toggle *Posting Langsung* mengikuti [`Docs/08`](./08_FIGMA_VS_FINAL_SPEC_DIFF.md) (Autopilot Accessibility, bukan tembak API Shopee).
  - **Suggested Commit**: `feat(ui): complete studio target device picker products and schedule`

- [x] **Micro-Step `5.4` — `BatchScreen` (Editor Bernomor, Target HP, Random Window & Async Progress)**
  - **Tujuan & File Target**: Membuat `BatchViewModel.kt` dan `BatchScreen.kt` (editor teks bernomor baris + validator live `1–6` produk per baris, Target HP A53/A54, `RandomWindowScheduleCard`, preview AI global, monitor progres async `202 Accepted` via SSE/polling, tombol retry baris gagal).
  - **Pre-Flight Collision Risk**: Inkonsistensi penomoran kartu (`3 Caption & Hashtag`) vs Figma/PRD; error pada 1 baris input harus jelas ditandai tanpa memblokir baris valid saat retry.
  - **Verification Gate**: Unit test parser format `Link TikTok | Link1, Link2` (uji 0, 1, 6, 7 produk, baris kosong, duplikat) + `./gradlew assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Enforce batas maksimal 50 baris per batch dan cooldown `>= 45` menit di UI maupun ViewModel.
  - **Suggested Commit**: `feat(ui): implement batchscreen with live parser and async progress`

- [x] **Micro-Step `5.5` — `QueueScreen` (4 Tab, Filter HP, Thumbnail Lokal, Aksi `⋮` & FAB)**
  - **Tujuan & File Target**: Membuat `QueueViewModel.kt` dan `QueueScreen.kt` (4 filter tab + counter, filter perangkat `HP Ini` / `Semua HP`, kartu dengan thumbnail tercache lokal, menu `⋮`: Jalankan Sekarang, Edit di Studio, Reschedule, Retry, Hapus + cleanup lokal & alarm, plus FAB `+ Tambah Video`).
  - **Pre-Flight Collision Risk**: Thumbnail `tiktokcdn.com` mati -> wajib pakai endpoint `/api/v1/thumbnails/{task_id}` yang di-cache Coil ke disk lokal HP; hapus antrean wajib membatalkan `ExactAlarm` dan menghapus file staging agar tidak jadi *orphan*.
  - **Verification Gate**: Unit test filter tab/perangkat & aksi hapus/reschedule + `./gradlew lintDebug testDebugUnitTest assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Pastikan penghapusan item juga membersihkan file MP4 & entri Room terkait tanpa menyisakan data yatim.
  - **Suggested Commit**: `feat(ui): implement queuescreen filters local thumbnails and item actions`

---

### Phase 6 — Android Eager Pre-Downloader, Staging Storage & Exact Scheduling (4 Micro-Steps)

- [x] **Micro-Step `6.1` — `MediaStoreHelper` (App-Private Staging & Just-in-Time MediaStore Publish)**
  - **Tujuan & File Target**: Membuat `MediaStoreHelper.kt` (`getExternalFilesDir(DIRECTORY_MOVIES)/staging/` untuk penyimpanan awal; fungsi `publishJustInTimeToMediaStore()` memakai `IS_PENDING = 1 -> 0` 3 detik sebelum buka Shopee; fungsi `deletePublishedAndStagingFiles()`) + unit tests.
  - **Pre-Flight Collision Risk**: Pada Android 11–14, mengisi folder `Movies/ShoFast/` berhari-hari sebelumnya mengotori Galeri dan gagal menjamin video jadi item #1 karena `DATE_ADDED` dibaca sistem saat insert. JIT Publish menutup risiko ini sepenuhnya.
  - **Verification Gate**: Unit test & instrumentasi logika URI/file lifecycle + verifikasi `READ_MEDIA_VIDEO` / scoped storage Android 11–14.
  - **Security & Anti-Bot Audit Gate**: File sementara berada di sandbox aplikasi sebelum tayang dan dihapus bersih setelah `completed`.
  - **Suggested Commit**: `feat(mediastore): add app-private staging and jit mediastore publisher`

- [x] **Micro-Step `6.2` — `VideoPreDownloadWorker` (Eager Pre-Download per Device & Verifikasi SHA-256)**
  - **Tujuan & File Target**: Membuat `VideoPreDownloadWorker.kt` (`WorkManager` streaming download MP4 + thumbnail lokal khusus item `target_device_id == currentDeviceId`), verifikasi checksum SHA-256 file terhadap metadata DB, ack `DELETE /api/v1/videos/cache/{task_id}`, dan fallback trigger jika video hilang.
  - **Pre-Flight Collision Risk**: A53 tidak boleh mengunduh antrean milik A54; download terputus harus mendukung `Range` resume atau retry eksponensial tanpa korupsi file setengah jadi.
  - **Verification Gate**: Unit test `VideoPreDownloadWorker` (sukses SHA-256 cocok, korupsi SHA-256 ditolak & retry, filter `target_device_id`) + `./gradlew testDebugUnitTest`.
  - **Security & Anti-Bot Audit Gate**: Validasi integritas SHA-256 mencegah file korup/terpotong masuk ke Shopee; header `Bearer` dipakai pada unduhan.
  - **Suggested Commit**: `feat(android): add eager pre-download worker with sha256 verification`

- [x] **Micro-Step `6.3` — `ExactAlarmScheduler`, Boot/Package Receivers & Android 14 ForegroundService**
  - **Tujuan & File Target**: Membuat `ExactAlarmScheduler.kt`, `ExactAlarmReceiver.kt`, `BootCompletedReceiver.kt` (menangani `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`), dan `AutopilotForegroundService.kt` (`FOREGROUND_SERVICE_SPECIAL_USE` + `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" .../>`).
  - **Pre-Flight Collision Risk**: Android 14 akan melemparkan `SecurityException`/`InvalidForegroundServiceTypeException` jika FGS `specialUse` tidak punya tag `<property>` di Manifest atau izin `SCHEDULE_EXACT_ALARM` belum diberikan.
  - **Verification Gate**: Unit test penjadwalan ulang seluruh alarm `ready`/`scheduled` dari Room DB pasca reboot + `./gradlew lintDebug assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Pastikan alarm hanya mengeksekusi item milik `currentDeviceId` dengan `status` valid (`ready`).
  - **Suggested Commit**: `feat(android): add exact alarm scheduler boot receivers and android 14 fgs`

- [x] **Micro-Step `6.4` — Alur Keyguard HP Harian (`isKeyguardLocked` → Notif → `ACTION_USER_PRESENT`)**
  - **Tujuan & File Target**: Membuat `KeyguardPromptManager.kt` & `UserPresentReceiver.kt` di `AutopilotForegroundService` (deteksi `KeyguardManager.isKeyguardLocked`; kirim notifikasi Heads-Up/Full-Screen prioritas tinggi *"Waktunya Posting Video #N — Buka kunci layar untuk memulai"*; tunggu `ACTION_USER_PRESENT` hingga 10 menit; jadwalkan Auto-Retry jika grace window habis).
  - **Pre-Flight Collision Risk**: `AccessibilityService` berjalan saat layar masih terkunci PIN/Sidik Jari akan menabrak lock screen dan gagal membuka Shopee.
  - **Verification Gate**: Unit test state transisi: layar terbuka langsung ke Overlay; layar terkunci memicu notif & menunggu unlock; unlock dalam 10m memicu Overlay; timeout >10m memicu retry.
  - **Security & Anti-Bot Audit Gate**: Tidak pernah mencoba mem-bypass lock screen atau menyimpan kredensial kunci layar pengguna.
  - **Suggested Commit**: `feat(android): add daily phone keyguard prompt and unlock grace window`

---

### Phase 7 — Android Execution Engine: Wake, Overlay & Accessibility State Machine (5 Micro-Steps)

- [x] **Micro-Step `7.1` — `WakeActivity`, `OverlayCountdownManager`, `[Batal]` Auto-Rescheduler & Mini HUD**
  - **Tujuan & File Target**: Membuat `WakeActivity.kt` (`PARTIAL_WAKE_LOCK` + `setShowWhenLocked`/`setTurnScreenOn`), `OverlayCountdownManager.kt` (10s countdown, `[Tunda 5 Menit]` + jitter, `[Batal]` → panggil `LocalRandomRescheduler` + sinkron API tanpa hapus MP4 staging, `[Jalan Sekarang]`, serta Mini Floating HUD langkah `1/7`–`7/7` + tombol darurat `[STOP]`).
  - **Pre-Flight Collision Risk**: Menghapus MP4 saat `[Batal]` ditekan akan merusak jadwal auto-reschedule berikutnya (terutama jika PC sedang mati). Kebocoran `WindowManager` view (`View not attached`) saat service berhenti mendadak.
  - **Verification Gate**: Unit test handler `[Tunda 5m]` & `[Batal]` auto-reschedule (verifikasi MP4 staging tetap ada) + `./gradlew lintDebug assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Tombol `[STOP]` wajib langsung menghentikan coroutine state machine dan melepaskan `WakeLock` secara bersih.
  - **Suggested Commit**: `feat(overlay): add wake activity countdown overlay and batal auto-rescheduler`

- [x] **Micro-Step `7.2` — `ShoFastAccessibilityService` Skeleton, `Humanizer` & Live Shopee Node Inspector**
  - **Tujuan & File Target**: Membuat `res/xml/accessibility_service_config.xml`, `ShoFastAccessibilityService.kt`, `Humanizer.kt` (`SecureRandom` 1.8–4.2s, `±12px` jitter, durasi sentuh 65–120ms), `NodeFinder.kt`, dan **Live Node Inspector Mode** (dry-run dumper ber-redaksi PII khusus untuk menangkap struktur UI `com.shopee.id` Bahasa Indonesia di Samsung A53/A54).
  - **Pre-Flight Collision Risk**: Hardcoding selector Shopee tanpa melihat node tree aktual `com.shopee.id` versi terpasang di A53/A54 hampir pasti gagal di lapangan.
  - **Verification Gate**: Unit test `Humanizer` (rentang delay & jitter bounds), unit test PII redaction dumper, dan uji langsung Node Inspector via `adb` pada Samsung A53/A54.
  - **Security & Anti-Bot Audit Gate**: S6 & S10 & Anti-Bot #4 — redaksi angka/uang/email/telepon pada log node dump, jeda acak manusiawi wajib di setiap aksi.
  - **Suggested Commit**: `feat(accessibility): add service skeleton humanizer and redacted node inspector`

- [x] **Micro-Step `7.3` — Accessibility State Machine Part A (`STATE_1` s/d `STATE_4` + Watchdog)**
  - **Tujuan & File Target**: Mengimplementasikan `STATE_1_LAUNCH_SHOPEE` (buka app, tutup popup promo), `STATE_2_PICK_GALLERY_VIDEO` (panggil JIT MediaStore Publish T-3s → buka Galeri → klik video #1), `STATE_3_VIDEO_EDITOR` (pertahankan Suara Asli), `STATE_4_INPUT_CAPTION` (`ACTION_SET_TEXT` utama, fallback clipboard terproteksi), plus Watchdog Timer per state.
  - **Pre-Flight Collision Risk**: Shopee memunculkan popup iklan/voucher acak di beranda; keyboard menutupi tombol `Lanjutkan`; `ACTION_SET_TEXT` gagal di input tertentu.
  - **Verification Gate**: Unit test transisi state machine + uji simulasi node tree hasil tangkapan Inspector A53/A54 + `./gradlew testDebugUnitTest assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: S10 tertutup (prioritaskan `ACTION_SET_TEXT` tanpa mengotori clipboard); setiap transisi melewati `Humanizer.humanDelay()`.
  - **Suggested Commit**: `feat(accessibility): implement state 1 to 4 shopee video preparation`

- [x] **Micro-Step `7.4` — Accessibility State Machine Part B (`STATE_5` Partial-Failure, `STATE_6`, `STATE_7`)**
  - **Tujuan & File Target**: Mengimplementasikan `STATE_5_ATTACH_PRODUCTS` (loop 1–6 produk dengan kebijakan **≥ 1 produk berhasil lanjut + log `warning` untuk yang gagal; 0 produk abort**), `STATE_6_PRE_POST_SAFETY_CHECK` (pastikan toggle share WA/IG/FB `OFF`), dan `STATE_7_POST_AND_VERIFY` (klik `Posting`, verifikasi sukses, update status `completed` ke Room + sync FastAPI, hapus MP4 MediaStore + staging, dan akhiri service).
  - **Pre-Flight Collision Risk**: Loop produk gagal total karena 1 barang OOS; tombol `Posting` tertekan padahal auto-share medsos nyala; file MP4 tertinggal setelah sukses.
  - **Verification Gate**: Unit test `STATE_5` (skenario 4/4 sukses, 3/4 sukses lanjut + warning, 0/4 sukses abort) + skenario `STATE_6` memaksa switch ke `OFF` + verifikasi cleanup di `STATE_7`.
  - **Security & Anti-Bot Audit Gate**: Memastikan 0 video tayang tanpa keranjang affiliate (`>= 1` produk wajib tersemat) dan tidak pernah menyentuh halaman Laporan Komisi Shopee.
  - **Suggested Commit**: `feat(accessibility): implement state 5 to 7 with partial product policy`

- [x] **Micro-Step `7.5` — Captcha/Login Instant Abort, Auto-Retry & Crash Recovery**
  - **Tujuan & File Target**: Menambahkan deteksi kata kunci `"Verifikasi"`, `"Captcha"`, `"Puzzle"`, `"Geser"`, `"Login"`, `"Masuk"` di seluruh state (instant-abort tanpa retry + notifikasi merah), logika Auto-Retry transien maks 2x (`+5m + jitter`), pemulihan state `processing` menggantung pasca crash proses, dan audit anti-bot lengkap.
  - **Pre-Flight Collision Risk**: Mencoba klik ulang saat Captcha tampil akan berisiko pembatasan akun Shopee; crash di tengah `processing` meninggalkan item nyangkut selamanya.
  - **Verification Gate**: Unit test deteksi Captcha/Login (memastikan `retry_count` tidak di-increment dan scheduler dibatalkan), unit test transien retry (`1/2`, `2/2`, lalu `failed`), dan `./gradlew lintDebug testDebugUnitTest assembleDebug`.
  - **Security & Anti-Bot Audit Gate**: Audit penuh seluruh [`AGENTS.md`](../AGENTS.md) Bagian 3 & [`Docs/05`](./05_ANDROID_ACCESSIBILITY_ENGINE.md).
  - **Suggested Commit**: `feat(accessibility): add captcha instant abort auto-retry and crash recovery`

---

### Phase 8 — Field Testing (A53 & A54), Production Ops & Signed Release (3 Micro-Steps)

- [ ] **Micro-Step `8.1` — Uji Lapangan Fisik di Samsung A53 & A54** *(Menunggu eksekusi fisik pada perangkat A53 & A54 — Runbook [`Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md`](./10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md) & skrip [`scripts/a53_a54_field_test_helper.ps1`](../scripts/a53_a54_field_test_helper.ps1) sudah siap; jangan buat/push tag `v1.0.0` sebelum 9 skenario fisik lulus)*
  - **Tujuan & File Target**: Menjalankan matriks uji E2E di perangkat nyata Samsung Galaxy A53 & A54 (2 akun Shopee berbeda):
    1. Layar terkunci PIN/Sidik Jari → notif Unlock → `ACTION_USER_PRESENT` → Overlay 10d.
    2. Klik `[Tunda 5 Menit]` (verifikasi jitter).
    3. Klik `[Batal]` → verifikasi auto-reschedule & MP4 staging tetap utuh.
    4. Upload 1 produk *Posting Langsung Sekarang*.
    5. Upload Batch 6 produk (dengan 1 produk simulasi OOS/tidak ketemu → verifikasi lanjut posting 5 produk + log warning).
    6. Matikan PC Windows lokal → verifikasi eksekusi 100% offline via Room → nyalakan PC → verifikasi sinkronisasi otomatis ke PostgreSQL.
    7. Reboot HP → verifikasi `BootCompletedReceiver` memulihkan `ExactAlarm`.
    8. Isolasi 2 HP (antrean A53 tidak pernah diambil A54).
    9. Simulasi layar Verifikasi/Captcha → verifikasi instant abort.
  - **Pre-Flight Collision Risk**: Selector Shopee Indonesia terbaru bergeser, OneUI Deep Sleeping Apps menunda alarm, atau ukuran timeout upload kurang pada video panjang.
  - **Verification Gate**: Semua 9 skenario uji lapangan lulus dan terdokumentasi di `automation_logs` + tabel Sign-Off [`Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md`](./10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md).
  - **Security & Anti-Bot Audit Gate**: Verifikasi log `automation_logs` bebas PII, jadwal acak tidak identik antar hari/HP, dan tidak ada file MP4 yatim tersisa pasca `completed`.
  - **Suggested Commit**: `test(android): verify e2e physical device matrix on samsung a53 and a54`

- [x] **Micro-Step `8.2` — Paket Ops Migrasi VPS Linux 24/7 (Siap Bulan Ke-3)**
  - **Tujuan & File Target**: Menyiapkan folder `deploy/` (`Caddyfile` Auto-HTTPS + `flush_interval -1` SSE, `docker-compose.prod.yml` GHCR + Managed PG / `--profile local-postgres`, `deploy/.env.example`, skrip cron `backup_pg.sh`, skrip `update_ytdlp.sh` non-root `PYTHONPATH` override + `--image`, dan `deploy/README.md`), hardening backend produksi (`rate_limit` sebelum `verify_bootstrap_key`, nonaktif `/docs` di `production`, tolak LAN HTTP `BASE_PUBLIC_URL` di `production`, `--proxy-headers --forwarded-allow-ips`), serta validasi `deploy/` pada `repo-guard.yml`.
  - **Pre-Flight Collision Risk**: Port PostgreSQL terekspos ke publik saat pindah VPS atau `yt-dlp` diblokir IP datacenter VPS.
  - **Verification Gate**: `docker compose -f deploy/docker-compose.prod.yml --env-file deploy/.env.example config` valid di CI `repo-guard.yml`; `Caddyfile` & skrip bash tervalidasi sintaksnya; seluruh test produksi backend lulus.
  - **Security & Anti-Bot Audit Gate**: HTTPS wajib di VPS, DB & API tidak terekspos port publik (internal Docker network `172.28.0.0/24` saja), CORS & firewall UFW terdokumentasi.
  - **Suggested Commit**: `chore(ops): add vps production deploy stack caddy https and maintenance scripts`

- [x] **Micro-Step `8.3` — Signed Release APK Pipeline (`release.yml`) & Audit Keamanan Akhir**
  - **Tujuan & File Target**: Memperbarui `android/app/build.gradle.kts` (signing dari env CI / `android/keystore.properties`, auto-inject `SHOFAST_VERSION_NAME`/`SHOFAST_VERSION_CODE`), memperkuat `proguard-rules.pro` (termasuk `com.shofast.app.data.local.**` / `PairedDeviceSummary`), memperbarui panduan URL Release (`*.ts.net` / `*.local` / `https://`) di `ServerPairingDialog` & `ServerUrlValidator`, menambahkan unsigned `assembleRelease` R8 smoke check di `android-ci.yml`, dan memperbarui [`.github/workflows/release.yml`](../.github/workflows/release.yml) dengan gate Backend + Android, fail-hard 4 GitHub Secrets signing, `apksigner verify` + `.sha256`, serta dukungan pre-release (`vX.Y.Z-rc.N`).
  - **Pre-Flight Collision Risk**: R8/ProGuard menghapus kelas model Ktor/Room/Kotlinx Serialization jika `proguard-rules.pro` belum lengkap.
  - **Verification Gate**: `./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease` lokal (termasuk uji signed APK dengan keystore sementara + `apksigner verify`) lulus 100% + validasi seluruh workflow YAML.
  - **Security & Anti-Bot Audit Gate**: S7 tertutup total; audit ulang seluruh S1–S10 dan checklist `AGENTS.md` 100% lulus. Tag rilis `v1.0.0` ditunda hingga Micro-Step `8.1` selesai di A53 & A54.
  - **Suggested Commit**: `ci(release): enforce signed release apk gates prerelease tags and r8 smoke check`

---

## 5. Register Audit Keamanan & Penutupannya (S1–S10)

| ID | Risiko / Temuan Audit | Ditutup Pada Micro-Step | Cara Verifikasi |
|---|---|---|---|
| **S1** | RLS publik `OR user_id IS NULL` memungkinkan `anon` CRUD | `0.1`, `1.2`, `1.3` | Supabase BaaS dihapus; seluruh akses lewat FastAPI + `devices.token_hash`. |
| **S2** | View `v_posting_productivity_today` tanpa `security_invoker` + bug tanggal UTC vs WIB | `0.1`, `1.2`, `3.2` | Query analitik pindah ke FastAPI service layer dengan `(posted_at AT TIME ZONE 'Asia/Jakarta')::date`. |
| **S3** | SSRF lewat URL arbitrary ke `yt-dlp` dan `httpx` Shopee parser | `2.1`, `2.2`, `2.6` | `url_validator.py` allowlist + validasi IP non-privat per redirect hop + adversarial `pytest`. |
| **S4** | Download endpoint tanpa auth, `task_id` lemah, CWE-22 path traversal, cache DELETE tak terdokumentasi | `1.3`, `2.4`, `2.5` | Auth header / HMAC signed URL + UUID 128-bit + regex + `Path.resolve().is_relative_to()` + spec `DELETE /videos/cache/{task_id}`. |
| **S5** | Cleartext HTTP diblokir targetSdk 34, secret polos di DataStore, `allowBackup` default `true`, token tanpa timing-safe check | `1.3`, `4.2` | `network_security_config.xml` (LAN-only debug/local), Android Keystore/Tink, `allowBackup="false"`, `hmac.compare_digest`. |
| **S6** | PII bocor di `debug_node_dump` & prompt injection / unvalidated input ke Gemini | `2.7`, `3.3`, `7.2` | Redaksi PII di `NodeFinder`/`dumpNodeTreeSummary`, batas panjang & 50 baris batch, Gemini `response_schema`. |
| **S7** | `release.yml` mempublikasikan Debug APK | `8.3` | Signed `assembleRelease` dengan R8/ProGuard & GitHub Secrets. |
| **S8** | `Dockerfile` berjalan sebagai `root` tanpa `HEALTHCHECK` & dependency tak terpin | `1.1` | Non-root `appuser`, `HEALTHCHECK`, pinned `requirements.txt`. |
| **S9** | `repo-guard.yml` hanya memeriksa nama file, bukan isi secret | `0.3` | Content-level secret scanner pada tracked files. |
| **S10** | Clipboard fallback memicu overlay tempel Android 12+ & meninggalkan teks | `7.3` | `ACTION_SET_TEXT` sebagai jalur utama, fallback clipboard hanya bila perlu dengan pembersihan aman. |

---

## 6. Catatan Lingkungan Lokal & Migrasi Bulan Ke-3

1. **Java & Android SDK Lokal**:
   - Gunakan **Android Studio JBR 17** (`C:\Program Files\Android\Android Studio\jbr`) sebagai `JAVA_HOME` agar identik dengan CI (`temurin 17`), bukan JDK 22 global.
   - `ANDROID_HOME`: `%LOCALAPPDATA%\Android\Sdk` (Android SDK 33 & 34 sudah terpasang).
2. **Docker Desktop**: Pastikan **Docker Desktop daemon** dalam keadaan menyala sebelum memulai Micro-Step `0.3` / `1.1`.
3. **Git Hooks Aktif**: Repositori memiliki `.git/hooks/pre-commit`, `.git/hooks/commit-msg`, dan `.git/hooks/post-commit` (otomatis `git push origin main` setelah setiap commit, kecuali diset `SHOFAST_NO_AUTOPUSH=1`).
4. **Checklist Migrasi PC Lokal → VPS Linux (Bulan Ke-3)**:
   - Jalankan `deploy/docker-compose.prod.yml` + Caddy HTTPS di VPS dengan `DATABASE_URL` Managed PostgreSQL yang sama.
   - Konfigurasikan `YTDLP_PROXY` bila IP VPS terkena rate-limit TikTok/Shopee.
   - Buka **Pengaturan Server** di aplikasi ShoFast pada Samsung A53 & A54, ubah Base URL ke `https://api.domainmu.com` (Device Token & antrean tidak berubah sama sekali).
