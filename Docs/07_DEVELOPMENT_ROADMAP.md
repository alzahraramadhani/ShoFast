# 07 — Struktur Proyek & Ringkasan Roadmap Pengembangan (ShoFast)

Dokumen ini memberikan peta struktur monorepo dan **ringkasan makro 9 fase** untuk membangun **ShoFast**. Rincian eksekusi operasional setiap hari (**40 Micro-Steps atomik** lengkap dengan protokol **5-Gate**: Pre-Flight Collision Check, Implementasi, Automated Test, Security/Anti-Bot Audit, dan Conventional Commit) berada pada dokumen induk [`09_IMPLEMENTATION_WORKFLOW.md`](09_IMPLEMENTATION_WORKFLOW.md).

---

## 1. Struktur Monorepo Resmi (`ShoFast/`)

```text
ShoFast/
├── AGENTS.md                         # Instruksi utama, aturan anti-bot & Git auto-push
├── Docs/                             # Seluruh spesifikasi & referensi visual Figma
│   ├── Design Figma/                 # 4 file desain referensi UI (.svg)
│   ├── 01_PRD_AND_FEATURES.md
│   ├── 02_SYSTEM_ARCHITECTURE.md
│   ├── 03_DATABASE_SCHEMA.md
│   ├── 04_BACKEND_API_SPEC.md
│   ├── 05_ANDROID_ACCESSIBILITY_ENGINE.md
│   ├── 06_UI_UX_DESIGN_SYSTEM.md
│   ├── 07_DEVELOPMENT_ROADMAP.md
│   ├── 08_FIGMA_VS_FINAL_SPEC_DIFF.md
│   ├── 09_IMPLEMENTATION_WORKFLOW.md # Master Workflow: 9 Fase / 40 Micro-Steps & 5-Gate
│   └── 10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md # Runbook Uji Fisik 9 Skenario Samsung A53/A54
├── deploy/                           # Konfigurasi produksi VPS 24/7 (Caddy HTTPS, pg_dump, update_ytdlp)
├── scripts/                          # Helper ADB & Live Shopee Node Inspector Windows (PowerShell)
├── backend/                          # Python FastAPI Single API + Docker + Alembic
│   ├── Dockerfile                    # Non-root appuser + HEALTHCHECK
│   ├── docker-compose.yml            # FastAPI + postgres:16-alpine (dev)
│   ├── alembic.ini
│   ├── alembic/
│   ├── requirements.txt
│   ├── .env.example
│   ├── app/
│   │   ├── db/                       # SQLAlchemy 2.0 async engine & 8 ORM models
│   │   ├── middleware/               # Device Token SHA-256 auth, rate limiter, headers
│   │   ├── models/                   # Pydantic schemas
│   │   ├── routers/                  # devices, settings, tiktok, media, shopee, ai, queue, logs, events(SSE)
│   │   └── services/                 # url_validator, media_signer, yt-dlp, ffmpeg, shopee, ai, scheduler, batch_worker
│   └── tests/                        # Pytest suite (migrations, SSRF, FFmpeg, scheduler, E2E)
└── android/                          # Native Android Project (Kotlin + Jetpack Compose)
    ├── build.gradle.kts
    ├── settings.gradle.kts
    └── app/
        └── src/main/
            ├── AndroidManifest.xml
            ├── res/
            │   ├── font/             # Plus Jakarta Sans
            │   └── xml/              # accessibility_service_config.xml, network_security_config.xml
            └── java/com/shofast/app/
                ├── data/             # Ktor REST+SSE client, Room Offline DB, SecurePrefs (Keystore), MediaStoreHelper
                ├── di/               # Hilt Modules
                ├── domain/           # Models, UseCases & LocalRandomRescheduler
                ├── service/          # ShoFastAccessibilityService, StateMachine, Humanizer, KeyguardPrompt, Overlay, Alarm
                └── ui/               # Theme (exact Figma hex), Navigation, Home, Studio, Batch, Queue
```

---

## 2. Ringkasan 9 Fase Makro (Detail 40 Micro-Steps di `Docs/09`)

1. **Phase 0 — Architecture Lock, Spec Reconciliation & CI Hardening (`0.1`–`0.3`)**:
   - Rekonsiliasi spesifikasi ke Managed PostgreSQL + FastAPI Single API + SSE + Room Cache + warna Figma `.svg`.
   - Kunci kontrak OpenAPI + skema 8 tabel multi-device (A53 & A54), serta hardening `backend-ci.yml` (`postgres:16-alpine`), `repo-guard.yml` (content secret scan), dan `release.yml`.
2. **Phase 1 — Backend Foundation, PostgreSQL & Security (`1.1`–`1.4`)**:
   - FastAPI scaffold + non-root Dockerfile + Managed PG pool (`sslmode=require`, `pool_pre_ping`, `pool_recycle=300`), migrasi awal Alembic, middleware Device Token SHA-256 + Signed Media URL, serta endpoint pairing/setting/logs.
3. **Phase 2 — Isolated Backend Media, Parser & AI Services (`2.1`–`2.7`)**:
   - `url_validator.py` (anti-SSRF), `tiktok_downloader.py`, `ffmpeg_processor.py` (zero-drift audio + semaphore + timeout), ekstraktor thumbnail WebP lokal, streaming HTTP Range + CWE-22 guard + `DELETE /cache`, `shopee_parser.py`, dan `ai_caption.py` (`gemini-3.5-flash-lite` schema-locked).
4. **Phase 3 — Backend Scheduler & Queue/Batch Orchestration (`3.1`–`3.4`)**:
   - Per-device `scheduler.py` (kuota + feasibility + circuit breaker), Single Queue CRUD + atomic device claim (`FOR UPDATE SKIP LOCKED`), crash-recoverable async batch `202 Accepted` (`batch_job_items` + SSE), serta backend E2E & security audit.
5. **Phase 4 — Android Core Foundation, Security & Offline Data Layer (`4.1`–`4.5`)**:
   - Scaffold Compose/Hilt/Ktor/Room/Media3 (JBR 17, targetSdk 34), `network_security_config.xml` + Keystore/Tink + `allowBackup="false"`, Room Offline Cache + `LocalRandomRescheduler`, Design System hex Figma `.svg`, dan dialog Pairing Server + 5-Permission OneUI Checker.
6. **Phase 5 — Android UI Screens (`5.1`–`5.5`)**:
   - Implementasi atomik per fitur: `HomeScreen`, `StudioScreen` (Part A & Part B dengan Target HP A53/A54), `BatchScreen` (editor bernomor + async progress), dan `QueueScreen` (4 tab + filter HP + thumbnail lokal + aksi `⋮`).
7. **Phase 6 — Android Eager Pre-Downloader, Staging & Exact Scheduling (`6.1`–`6.4`)**:
   - `MediaStoreHelper` (app-private staging + Just-in-Time MediaStore Publish T-3 detik), `VideoPreDownloadWorker` (verifikasi SHA-256 + ack delete cache), `ExactAlarmScheduler` + boot/package receivers + Android 14 FGS, serta Daily Phone Keyguard Flow (`ACTION_USER_PRESENT` grace window 10m).
8. **Phase 7 — Android Execution Engine: Wake, Overlay & Accessibility (`7.1`–`7.5`)**:
   - `WakeActivity` + `OverlayCountdownManager` (`[Batal]` = Auto-Reschedule tanpa hapus MP4), `Humanizer` + **Live Shopee Node Inspector Mode** di A53/A54 Bahasa Indonesia, `STATE_1`–`STATE_7` (`STATE_5` ≥ 1 produk lanjut + warning, 0 abort), dan Captcha instant abort + Auto-Retry.
9. **Phase 8 — Field Testing (A53 & A54), Production Ops & Signed Release (`8.1`–`8.3`)**:
   - Matriks uji fisik 9 skenario di Samsung A53 & A54 (termasuk mode PC mati 100% offline), paket ops migrasi VPS bulan ke-3 (`Caddy` HTTPS + `pg_dump` + update `yt-dlp`), serta signed `assembleRelease` (R8/ProGuard) dan audit keamanan akhir.
