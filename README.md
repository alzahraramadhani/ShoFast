# ⚡ ShoFast — Shopee Affiliate Video Automation System

[![Repo Guard](https://github.com/alzahraramadhani/ShoFast/actions/workflows/repo-guard.yml/badge.svg)](https://github.com/alzahraramadhani/ShoFast/actions/workflows/repo-guard.yml)
[![Backend CI](https://github.com/alzahraramadhani/ShoFast/actions/workflows/backend-ci.yml/badge.svg)](https://github.com/alzahraramadhani/ShoFast/actions/workflows/backend-ci.yml)
[![Android CI](https://github.com/alzahraramadhani/ShoFast/actions/workflows/android-ci.yml/badge.svg)](https://github.com/alzahraramadhani/ShoFast/actions/workflows/android-ci.yml)
[![Release CD](https://github.com/alzahraramadhani/ShoFast/actions/workflows/release.yml/badge.svg)](https://github.com/alzahraramadhani/ShoFast/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-red.svg)](LICENSE)

> **ShoFast** is a multi-device **Shopee Affiliate Video** automation system (e.g., Samsung Galaxy A53 & A54 with separate Shopee accounts) built on a *Hybrid* architecture (**Native Android Kotlin + Room Offline Cache + Python FastAPI Single API + Managed PostgreSQL 16+**). It downloads TikTok videos without watermarks, scrubs media fingerprints via zero-drift FFmpeg (anti-duplicate), generates unique AI captions and hashtags with Google Gemini, schedules uploads per device using stratified random time windows (*anti-bot*), and automatically publishes videos with **1–6 affiliate product carts** inside the official Shopee Android app (`com.shopee.id`).

---

## ✨ Key Features

- **🎬 TikTok Clean HD Downloader (`yt-dlp`) & Local Thumbnails** — Downloads videos from `vt.tiktok.com`, `vm.tiktok.com`, and `tiktok.com` URLs without watermarks in up to 1080p MP4 quality and caches local WebP thumbnails to avoid TikTok CDN URL expiry.
- **🛡️ FFmpeg Zero-Drift Anti-Duplicate Pipeline** — Strips all TikTok metadata/EXIF tags (`-map_metadata -1`) and applies imperceptible frame/audio micro-mutations (without A/V lip-sync drift) so the SHA-256 hash and visual fingerprint are 100% unique.
- **🤖 Smart Per-Video AI Captions (`gemini-3.5-flash-lite`)** — Generates `[HOOK]`, persuasive review body, CTA, and `#Hashtags` that are **unique for every individual video**, even in async *Batch Ingestion* mode (`202 Accepted`).
- **🎲 Per-Device Anti-Bot Stratified Random Scheduler** — Isolates daily quotas (`N videos/day`) and active time windows (`09:00 – 17:00 WIB`) **per `target_device_id`** (A53 vs A54), enforcing a safe minimum cooldown (`>= 45 minutes`) with randomized minutes and seconds.
- **🛒 Automated 1–6 Affiliate Cart Tagging (`AccessibilityService`)** — Searches and attaches 1 to 6 Shopee affiliate products per video inside `com.shopee.id` using humanized delays (1.8–4.2s random) and jittered tap coordinates (`±12px`), continuing as long as `>= 1` product attaches.
- **📱 Daily Phone Keyguard Flow + `WakeActivity` + 10s Overlay** — Prompts unlock on PIN/fingerprint phones (`ACTION_USER_PRESENT`), displays a 10-second interactive countdown overlay (`Snooze 5 Min` / `Cancel` auto-reschedule), and shows a Mini Floating HUD with emergency `[STOP]`.
- **🧹 Eager Staging + Just-in-Time MediaStore Publish** — Eagerly pre-downloads MP4s to *app-private staging* (`getExternalFilesDir`) + Room Offline DB (so a local PC can shut down for days without missing schedules), publishes to public `MediaStore` (`IS_PENDING = 1 -> 0`) 3 seconds before Shopee opens, and auto-deletes after `completed`.

---

## 🔒 Anti-Bot Security Principles (Strict Rules)

To protect the user's Shopee Affiliate accounts from `af-ac-enc-dat`, `x-sap-ri` anti-bot flags, or account restrictions (`F01`/`D01`):
1. **No Private API or Cookie Scraping**: ShoFast never intercepts WebView cookies or calls Shopee's private internal APIs.
2. **No Commission Screen or Scraping**: ShoFast intentionally omits any Commission tracking or scraping module; real-time commission balances are checked manually inside the official Shopee app.
3. **Human-Like Automation**: Per-device randomized schedules, natural delays, coordinate jitter, external social auto-share toggles verified `OFF`, and instant abort without auto-retry whenever a Captcha or login verification prompt appears.

---

## 🏗️ System Architecture

```mermaid
flowchart LR
    A["TikTok Link + Target HP"] --> B["FastAPI + url_validator + yt-dlp"]
    B --> C["FFmpeg Zero-Drift + Thumb WebP"]
    C --> D["Temp Server Cache"]
    E["Gemini 3.5 Flash Lite"] --> F["Unique AI Caption"]
    G["Per-Device Stratified Scheduler"] --> H[("Managed PostgreSQL 16+\n(Local Docker PG Dev)")]
    F --> H
    H <-->|REST + SSE (Device Token)| API["FastAPI Single API"]
    D -->|Eager Pre-Download MP4| I["Android Staging + Room Cache"]
    API <-->|Sync| I
    I -->|Keyguard + 10s Overlay + JIT T-3s| J["ShoFastAccessibilityService"]
    J -->|Upload + Tag 1-6 Carts| K["Shopee App (com.shopee.id)"]
    J -->|Auto-Delete MP4| I
```

### Tech Stack

| Layer | Technology |
|---|---|
| **Mobile App & Executor** | Native Android **Kotlin**, **Jetpack Compose** (Material 3), Hilt, Coroutines, **Ktor Client (REST + SSE)**, **Room SQLite Offline Cache**, **Media3 ExoPlayer**, **Android Keystore/Tink**, WorkManager, AlarmManager, MediaStore, `AccessibilityService`, `SYSTEM_ALERT_WINDOW` |
| **Backend Single API** | **Python 3.11+**, **FastAPI**, **SQLAlchemy 2.0 (async)**, **Alembic**, `yt-dlp`, **FFmpeg**, **Google Gemini API (`gemini-3.5-flash-lite`)**, Docker |
| **Database** | **Managed PostgreSQL 16+** (Neon/Railway in prod with `sslmode=require`, `pool_pre_ping=True`, `pool_recycle=300`; `postgres:16-alpine` Docker in dev/CI) |
| **CI/CD & DevOps** | **GitHub Actions** (Repo Guard with content secret scan, Ruff, Pytest + Postgres 16, Alembic check, Docker Buildx, Gradle Lint/Unit Test/APK Artifact, GHCR Release) |

---

## 🎨 UI/UX Design (4 Figma Screens)

All Android screens follow the visual design references located in [`Docs/Design Figma/`](Docs/Design%20Figma):

| Screen | Functional Overview | Design Reference |
|---|---|---|
| **Home** | Accessibility Service & 5-Permission OneUI checker, Next Scheduled Post (`Video #N`), Quick Actions, & Recent Activity | [`Home Page.svg`](Docs/Design%20Figma/Home%20Page.svg) |
| **Content Studio** | Single-post creation: Target HP selector, Clean HD TikTok fetch, Media3 Preview, AI Caption, Multi-Product Tagger (1–6), & Immediate Post toggle | [`Studio Page.svg`](Docs/Design%20Figma/Studio%20Page.svg) |
| **Batch Ingestion** | Target HP selector, multi-line input (`TikTok Link \| Product 1, Product 2`), per-video unique AI captions (`202 Accepted` async), & **Random Time Window Scheduler** | [`Batch Page.svg`](Docs/Design%20Figma/Batch%20Page.svg) |
| **Queue Manager** | Device filter (`HP Ini` / `Semua HP`), status filter tabs (`Terjadwal`, `Diproses`, `Berhasil`, `Gagal`), auto/manual retry, reschedule, & quick actions | [`Antrean Page.svg`](Docs/Design%20Figma/Antrean%20Page.svg) |

---

## 📁 Monorepo Structure

```text
ShoFast/
├── .github/
│   ├── ISSUE_TEMPLATE/
│   │   ├── bug_report.yml
│   │   └── feature_request.yml
│   ├── workflows/
│   │   ├── repo-guard.yml          # Filename & content secret scan, YAML/OpenAPI/deploy validation & Conventional Commits
│   │   ├── backend-ci.yml          # Ruff lint, Alembic migration & Pytest against postgres:16-alpine, Docker build
│   │   ├── android-ci.yml          # Gradle lint, unit tests, Debug APK artifact & unsigned R8 Release smoke check
│   │   └── release.yml             # Gated SemVer/pre-release Docker GHCR push & Signed Release APK + SHA-256
│   ├── CODEOWNERS
│   └── PULL_REQUEST_TEMPLATE.md
├── Docs/
│   ├── Design Figma/               # 4 UI visual design references (.svg)
│   ├── 01_PRD_AND_FEATURES.md
│   ├── 02_SYSTEM_ARCHITECTURE.md
│   ├── 03_DATABASE_SCHEMA.md
│   ├── 04_BACKEND_API_SPEC.md
│   ├── 05_ANDROID_ACCESSIBILITY_ENGINE.md
│   ├── 06_UI_UX_DESIGN_SYSTEM.md
│   ├── 07_DEVELOPMENT_ROADMAP.md
│   ├── 08_FIGMA_VS_FINAL_SPEC_DIFF.md
│   ├── 09_IMPLEMENTATION_WORKFLOW.md
│   ├── 10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md  # 9-scenario Samsung A53 & A54 field-test runbook
│   └── openapi.yaml                # Official OpenAPI 3.1.0 REST + SSE + Offline Sync contract
├── backend/                        # Python FastAPI Single API + Docker + Alembic (Phase 1–3)
├── android/                        # Kotlin + Jetpack Compose App (Phase 4–7)
├── deploy/                         # Production Linux VPS configs (Caddy Auto-HTTPS, pg_dump, update_ytdlp)
├── scripts/                        # Windows PowerShell ADB & Live Shopee Node Inspector helper
├── AGENTS.md                       # AI coding agent instructions, anti-bot & mandatory Git auto-push rules
├── CONTRIBUTING.md                 # GitHub Flow, Conventional Commits & local Windows toolchain guide
├── LICENSE                         # MIT License
├── .gitattributes
├── .gitignore
└── README.md
```

---

## 🚀 Quick Start

### 1. Run the FastAPI Backend & Database (Local Windows PC or VPS via Docker)
```bash
git clone https://github.com/alzahraramadhani/ShoFast.git
cd ShoFast/backend
cp .env.example .env
# Configure DATABASE_URL (Managed PostgreSQL or local postgres:16-alpine), ADMIN_BOOTSTRAP_KEY, MEDIA_SIGNING_SECRET, and GEMINI_API_KEY
docker compose up --build -d
```
The server listens on port `8000` (interactive Swagger docs available at `http://localhost:8000/docs`).

### 2. Build the Android App (Windows JBR 17)
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd ShoFast\android
.\gradlew assembleDebug
```
Install the APK on Samsung A53 / A54, pair with your Server URL & 256-bit Device Token in Server Settings, and complete the **5-Permission + Samsung OneUI** checklist (`Allow Restricted Settings`, `Accessibility`, `Overlay`, `Exact Alarm`, `Battery Unrestricted`, `POST_NOTIFICATIONS`).

> **Release APK Connectivity Policy (`network_security_config.xml`)**:
> Release builds enforce strict `cleartextTrafficPermitted="false"` for raw IP addresses (raw `http://192.168.x.x:8000` is blocked).
> - **Months 1–3 (Local Windows PC)**: Connect using **Tailscale Serve HTTPS (`https://<pc>.tailnet.ts.net`)**, Tailscale MagicDNS (`http://<pc>.tailnet.ts.net:8000`), or mDNS (`http://<pc>.local:8000`).
> - **Month 3+ (24/7 Linux VPS)**: Deploy [`deploy/`](deploy/README.md) with Caddy Auto-HTTPS, point Android Server Settings to **`https://api.domainmu.com`**, and enable **Mode Produksi Ketat (Wajib HTTPS)** (no APK recompile required).

### 3. Production VPS Deploy & Signed Release Setup
- **VPS Linux 24/7 Deployment (Caddy HTTPS, Managed PG, Backup, `yt-dlp` maintenance)**: See [`deploy/README.md`](deploy/README.md).
- **Android Release Keystore & GitHub Secrets (`release.yml`)**: See [`CONTRIBUTING.md`](CONTRIBUTING.md#3-rilis-keystore-android--github-secrets-semver).
- **Samsung A53/A54 Physical Field-Test Runbook (Micro-Step 8.1)**: See [`Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md`](Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md) and [`scripts/a53_a54_field_test_helper.ps1`](scripts/a53_a54_field_test_helper.ps1).

---

## 🔄 Git Workflow & CI/CD Pipelines

This repository follows **GitHub Flow** and **Conventional Commits** (`<type>(<scope>): <subject>`). See [`CONTRIBUTING.md`](CONTRIBUTING.md) for complete guidelines.

| Workflow | Trigger | Purpose |
|---|---|---|
| `repo-guard.yml` | Every `push` & `pull_request` | Blocks forbidden files & scans file contents for leaked secrets, validates workflow YAML, OpenAPI 3.1.0 & `deploy/` configs, and enforces *Conventional Commits*. |
| `backend-ci.yml` | Changes in `backend/**` | Runs `ruff check`, Alembic migrations + `pytest` against `postgres:16-alpine`, and verifies the backend `Dockerfile` build. |
| `android-ci.yml` | Changes in `android/**` | Runs `lintDebug`, `testDebugUnitTest`, `assembleDebug`, an unsigned `assembleRelease` R8 smoke check, and uploads the Debug APK artifact. |
| `release.yml` | SemVer tags `v*.*.*` (incl. `-rc.N`) / `workflow_dispatch` | Runs full Backend & Android gates, pushes the backend container image to `ghcr.io/alzahraramadhani/shofast-backend` (skipping `:latest`/`major.minor` on pre-releases), builds a strict-signed Release APK + `.sha256`, and publishes a GitHub Release. |

---

## 📚 Documentation Index

- [`AGENTS.md`](AGENTS.md) — Core AI coding agent guide, anti-bot safeguards & mandatory Git auto-push rules
- [`CONTRIBUTING.md`](CONTRIBUTING.md) — Branching model, Conventional Commits, local toolchain setup & release tagging
- [`Docs/01_PRD_AND_FEATURES.md`](Docs/01_PRD_AND_FEATURES.md) — Product requirements & 4-screen feature specs
- [`Docs/02_SYSTEM_ARCHITECTURE.md`](Docs/02_SYSTEM_ARCHITECTURE.md) — Hybrid architecture & video storage lifecycle
- [`Docs/03_DATABASE_SCHEMA.md`](Docs/03_DATABASE_SCHEMA.md) — PostgreSQL 16+ schema & Alembic migrations spec
- [`Docs/04_BACKEND_API_SPEC.md`](Docs/04_BACKEND_API_SPEC.md) — FastAPI REST/SSE contract, FFmpeg pipeline & Stratified Random Scheduler
- [`Docs/openapi.yaml`](Docs/openapi.yaml) — Official machine-readable OpenAPI 3.1.0 contract
- [`Docs/05_ANDROID_ACCESSIBILITY_ENGINE.md`](Docs/05_ANDROID_ACCESSIBILITY_ENGINE.md) — Android Accessibility Service state machine, Keyguard flow & Humanizer engine
- [`Docs/06_UI_UX_DESIGN_SYSTEM.md`](Docs/06_UI_UX_DESIGN_SYSTEM.md) — Exact Figma `.svg` design tokens & Jetpack Compose UI mapping
- [`Docs/07_DEVELOPMENT_ROADMAP.md`](Docs/07_DEVELOPMENT_ROADMAP.md) — Monorepo layout & 9-phase macro roadmap
- [`Docs/08_FIGMA_VS_FINAL_SPEC_DIFF.md`](Docs/08_FIGMA_VS_FINAL_SPEC_DIFF.md) — Summary of differences between initial Figma designs and final specs
- [`Docs/09_IMPLEMENTATION_WORKFLOW.md`](Docs/09_IMPLEMENTATION_WORKFLOW.md) — Master 40-micro-step implementation workflow & 5-Gate security/collision protocol
- [`Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md`](Docs/10_PHYSICAL_DEVICE_FIELD_TEST_RUNBOOK.md) — Samsung A53 & A54 9-scenario physical device field-test runbook (Micro-Step 8.1)
- [`deploy/README.md`](deploy/README.md) — Production Linux VPS 24/7 migration, Caddy Auto-HTTPS, UFW, backup & `yt-dlp` ops guide

---

<p align="center">
  <strong>Copyright © 2026 ShoFast</strong><br/>
  Developed by <strong>Al Zahra Ramadhani</strong> and <strong>Dalvin Widya Purnama</strong>.<br/>
  Released under the <a href="LICENSE">MIT License</a>.
</p>
