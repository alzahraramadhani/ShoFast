# 04 — Spesifikasi Backend API, FFmpeg Anti-Duplikat & Algoritma Jadwal Acak (FastAPI)

Backend **ShoFast** dibangun menggunakan **Python 3.11+ (FastAPI Single API)** dengan **SQLAlchemy 2.0 (async)** + **Alembic** + **Managed PostgreSQL 16+**, dikemas dalam Docker (berjalan di PC Windows lokal bulan 1–3, lalu pindah ke VPS Linux 24/7 bulan ke-3+).

---

## 1. Struktur Folder Backend (`backend/`)

```text
backend/
├── Dockerfile                     # Non-root appuser + HEALTHCHECK + ffmpeg/alembic
├── docker-compose.yml             # FastAPI + postgres:16-alpine (dev) + resource limits
├── alembic.ini
├── alembic/
│   ├── env.py
│   └── versions/
│       └── 0001_initial_schema.py
├── requirements.txt               # Versi dependensi ter-pin
├── .env.example
├── app/
│   ├── main.py                    # Entrypoint FastAPI, CORS, Security Headers, TTL worker
│   ├── config.py                  # Pydantic BaseSettings (.env loader & DB pool tuning)
│   ├── db/
│   │   ├── session.py             # AsyncEngine (sslmode=require, pool_pre_ping, pool_recycle=300)
│   │   └── models.py              # SQLAlchemy 2.0 ORM models (8 tabel)
│   ├── middleware/
│   │   ├── auth.py                # Verifikasi Device Token (SHA-256 + hmac.compare_digest)
│   │   └── security.py            # Rate limiting & security headers
│   ├── models/
│   │   └── schemas.py             # Pydantic request & response schemas
│   ├── routers/
│   │   ├── auth_devices.py        # /api/v1/devices/* (Pairing A53/A54, List, Revoke)
│   │   ├── settings.py            # /api/v1/settings (Per-device window, quota, cooldown)
│   │   ├── tiktok.py              # /api/v1/tiktok/fetch
│   │   ├── media.py               # /api/v1/videos/download|cache & /api/v1/thumbnails/*
│   │   ├── shopee.py              # /api/v1/shopee/resolve-product
│   │   ├── ai.py                  # /api/v1/ai/generate-caption
│   │   ├── queue.py               # /api/v1/queue/* & /api/v1/analytics/today
│   │   ├── logs.py                # /api/v1/logs/* & unread badge ack
│   │   └── events.py              # /api/v1/events/stream (SSE realtime)
│   └── services/
│       ├── url_validator.py       # Domain allowlist & anti-SSRF IP check lintas redirect
│       ├── media_signer.py        # Short-lived HMAC signed URL untuk ExoPlayer/Coil
│       ├── tiktok_downloader.py   # Async yt-dlp wrapper + duplicate check + thumb extractor
│       ├── ffmpeg_processor.py    # Async anti-duplikat zero-drift + semaphore + timeout
│       ├── shopee_parser.py       # SSRF-safe redirect resolver & slug fallback
│       ├── ai_caption.py          # Modular LLM Provider (gemini-3.5-flash-lite + response_schema)
│       ├── scheduler.py           # Per-device Stratified Random Windowing + circuit breaker
│       └── batch_worker.py        # Crash-recoverable async batch ingestion worker
└── tests/                         # Pytest suite (migrations, SSRF, FFmpeg, scheduler, E2E)
```

---

## 2. Daftar Variabel Lingkungan (`.env`)

```env
APP_ENV=development
BASE_PUBLIC_URL=http://192.168.1.10:8000

# Managed PostgreSQL (Neon/Railway: sertakan sslmode=require) atau local docker postgres:16-alpine
DATABASE_URL=postgresql+asyncpg://shofast:shofast@postgres:5432/shofast
DB_POOL_PRE_PING=true
DB_POOL_RECYCLE=300

# Auth & Media Signing
ADMIN_BOOTSTRAP_KEY=ganti_dengan_bootstrap_key_minimal_32_byte_hex
MEDIA_SIGNING_SECRET=ganti_dengan_signing_secret_minimal_32_byte_hex
MEDIA_URL_TTL_SECONDS=900

# AI Provider
LLM_PROVIDER=gemini
GEMINI_API_KEY=AIzaSy...
GEMINI_MODEL=gemini-3.5-flash-lite
OPENAI_API_KEY=
GROQ_API_KEY=

# Media & FFmpeg Guardrails
TEMP_VIDEO_DIR=/tmp/shofast_cache
VIDEO_CACHE_TTL_HOURS=24
MAX_CONCURRENT_FFMPEG=1
FFMPEG_TIMEOUT_SECONDS=120
MAX_DOWNLOAD_SIZE_MB=150
YTDLP_PROXY=
```

---

## 3. Keamanan Endpoint, Anti-SSRF & Kontrak REST + SSE

Spesifikasi OpenAPI 3.1.0 yang dapat dibaca mesin (*canonical contract*) didefinisikan pada [`Docs/openapi.yaml`](openapi.yaml). Seluruh implementasi router FastAPI (`backend/app/routers/`) dan klien Ktor Android (`android/`) **wajib** 100% mematuhi skema tersebut.

### 3.1. Autentikasi & Proteksi Path
- **Endpoint Publik**: Hanya `GET /health` (liveness) yang terbuka tanpa autentikasi. `GET /health/ready` melakukan check `SELECT 1` ke PostgreSQL.
- **Device Bearer Token**: Seluruh endpoint `/api/v1/*` mewajibkan header `Authorization: Bearer <DEVICE_TOKEN>`. Backend menghitung SHA-256 digest token, mencocokkan terhadap `devices.token_hash` dengan `hmac.compare_digest` (saat `is_active = true`), dan menyuntikkan `current_device` ke konteks request.
- **Short-Lived Signed Media URL**: Karena `Media3 ExoPlayer` dan `Coil` tidak selalu mengirim custom header dengan mudah, `GET /api/v1/videos/download/{task_id}` dan `GET /api/v1/thumbnails/{task_id}` menerima otorisasi **baik** `Authorization: Bearer` **maupun** query parameter `?exp=<unix>&sig=<hmac_sha256>` berumur pendek (`MEDIA_URL_TTL_SECONDS=900`).
- **Proteksi CWE-22 (Path Traversal)**: Setiap `{task_id}` wajib memenuhi regex ketat `^[a-zA-Z0-9_-]{16,64}$` (dibuat dengan `uuid.uuid4().hex` / ≥128-bit entropi) dan path tujuan wajib lolos `resolved_path.is_relative_to(TEMP_VIDEO_DIR.resolve())`.

### 3.2. Proteksi SSRF (`app/services/url_validator.py`)
Seluruh URL eksternal sebelum disentuh `yt-dlp` maupun `httpx` wajib melewati validator ini:
1. Skema wajib `https` (atau `http` hanya jika domain shortlink resmi sebelum redirect ke `https`), tolak `file://`, `ftp://`, `gopher://`, serta URL ber-userinfo (`https://tiktok.com@evil.com`).
2. **Allowlist Domain Ketat**:
   - TikTok: `tiktok.com`, `www.tiktok.com`, `m.tiktok.com`, `vt.tiktok.com`, `vm.tiktok.com`.
   - Shopee: `shopee.co.id`, `www.shopee.co.id`, `s.shopee.co.id`, `shp.ee`.
3. **DNS & IP Guard Pada Setiap Hop Redirect**: Resolusi hostname dengan `socket.getaddrinfo`, pastikan tidak satu pun IP merupakan loopback (`127.0.0.0/8`, `::1`), private (`10/8`, `172.16/12`, `192.168/16`, `fc00::/7`), link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`), multicast, atau reserved. `httpx` dijalankan dengan `follow_redirects=False` dan melakukan iterasi redirect manual maksimal 5 hop dengan validasi ulang di setiap hop.
4. `yt-dlp` dipanggil via `asyncio.create_subprocess_exec` (tanpa shell) dengan flag wajib `--allowed-extractors tiktok --no-playlist --max-filesize 150M`.

### 3.3. Daftar Endpoint Inti
- **Devices & Settings**:
  - `POST /api/v1/devices/pair` (dilindungi `X-Admin-Bootstrap-Key`, menerbitkan `device_id` + `device_token` 256-bit sekali tampil untuk A53/A54 dan membuat baris default `device_settings`)
  - `GET /api/v1/devices` & `POST /api/v1/devices/{device_id}/revoke`
  - `GET /api/v1/settings` & `PUT /api/v1/settings` (terisolasi per device)
- **Media & AI**:
  - `POST /api/v1/tiktok/fetch` → mengembalikan `task_id` (128-bit+), `tiktok_video_id`, `is_duplicate_warning` (jika pernah dipakai di `target_device_id`), `thumbnail_url` (`/api/v1/thumbnails/{task_id}?exp=...&sig=...`), `download_url` (`/api/v1/videos/download/{task_id}?exp=...&sig=...`), `file_hash_sha256`.
  - `GET /api/v1/thumbnails/{task_id}` → menyajikan thumbnail WebP/JPEG lokal (~25 KB, bebas masalah expiry CDN TikTok 1–6 jam).
  - `GET /api/v1/videos/download/{task_id}` → streaming MP4 dengan dukungan penuh HTTP `Range` (`206 Partial Content`) untuk *resume download*.
  - `DELETE /api/v1/videos/cache/{task_id}` → menghapus file MP4 sementara di `/tmp/shofast_cache` segera setelah Android memverifikasi SHA-256 hasil pre-download (dengan TTL fallback `max(24h, scheduled_at + 6h)` serta lazy on-demand re-fetch bila cache sempat terhapus).
  - `POST /api/v1/shopee/resolve-product` → SSRF-safe redirect resolution + OpenGraph / fallback slug (`shop_id`, `item_id`, `product_name`; HTTP 403 tidak boleh crash).
  - `POST /api/v1/ai/generate-caption` → `gemini-3.5-flash-lite` dengan `response_schema` JSON ketat dan sanitasi panjang input/anti-prompt-injection.
- **Queue, Batch, Sync, Logs & SSE**:
  - `POST /api/v1/queue/single`, `GET /api/v1/queue` (mendukung delta sync `?updated_since=`), `GET /api/v1/queue/{id}`, `PATCH /api/v1/queue/{id}` (dengan `expected_version`), `POST /api/v1/queue/{id}/reschedule`, `POST /api/v1/queue/{id}/retry`, `DELETE /api/v1/queue/{id}`
  - `POST /api/v1/queue/claim-next` → atomic claim memakai `SELECT ... FOR UPDATE SKIP LOCKED` terfilter `target_device_id` milik token pemanggil.
  - `PATCH /api/v1/queue/{id}/status` (wajib menyertakan `expected_version` → `409 VERSION_CONFLICT` bila usang)
  - `POST /api/v1/queue/batch` → validasi maks 50 baris & 1–6 produk/baris, simpan `batch_jobs` + `batch_job_items`, langsung kembalikan **`202 Accepted`** dengan `batch_id`, lalu worker async memproses dengan bounded concurrency & pemulihan crash.
  - `GET /api/v1/queue/batch/{batch_id}` & `POST /api/v1/queue/batch/{batch_id}/retry-failed`
  - `POST /api/v1/sync/offline-batch` → sinkronisasi idempoten mutasi Room Android (`client_mutation_id`) setelah PC/VPS kembali online.
  - `GET /api/v1/analytics/today`, `GET /api/v1/logs`, `POST /api/v1/logs` (idempoten via `client_event_id`), `POST /api/v1/logs/ack-read`, `GET /api/v1/events/stream` (SSE).

### 3.4. Standar Error Envelope & Katalog Error Code
Seluruh respons error (`4xx` / `5xx`) wajib mengembalikan amplop JSON seragam berikut:

```json
{
  "error": {
    "code": "VERSION_CONFLICT",
    "message": "Versi item antrean sudah berubah di server.",
    "details": { "expected_version": 2, "actual_version": 3 },
    "request_id": "8e3b9f58-4a8e-4e92-8b3d-2f93cb1a1b02"
  }
}
```

| HTTP | Error Code | Kapan Digunakan |
|---|---|---|
| `401` | `UNAUTHORIZED`, `DEVICE_REVOKED`, `INVALID_MEDIA_SIGNATURE`, `MEDIA_SIGNATURE_EXPIRED` | Token bearer hilang/salah/dicabut atau tanda tangan HMAC URL media tidak valid/kedaluwarsa. |
| `403` | `FORBIDDEN_DEVICE_SCOPE` | Device mencoba memodifikasi resource atau mengklaim antrean milik device lain di luar cakupan izinnya. |
| `400` | `INVALID_URL`, `SSRF_BLOCKED`, `TASK_ID_INVALID` | URL melanggar domain allowlist / IP non-publik per hop atau `task_id` tidak memenuhi `^[a-zA-Z0-9_-]{16,64}$`. |
| `404`/`410` | `NOT_FOUND`, `CACHE_EXPIRED` | Resource tidak ditemukan atau file MP4 sementara di cache sudah melewati TTL (sebelum lazy re-fetch). |
| `409` | `VERSION_CONFLICT` | Optimistic concurrency lock gagal (`expected_version != current.version`). |
| `422` | `VALIDATION_ERROR`, `PRODUCT_LIMIT_EXCEEDED`, `BATCH_LINE_LIMIT_EXCEEDED`, `WINDOW_INFEASIBLE` | Validasi Pydantic gagal, produk > 6, baris batch > 50, atau `(daily_quota - 1) * min_cooldown_minutes >= window`. |
| `429` | `RATE_LIMITED` | Batas rate request terlampaui (terutama endpoint pairing/fetch). |
| `502`/`504` | `TIKTOK_FETCH_FAILED`, `FFMPEG_FAILED`, `FFMPEG_TIMEOUT`, `AI_PROVIDER_ERROR`, `INTERNAL_ERROR` | Kegagalan eksternal `yt-dlp`/FFmpeg/Gemini atau timeout eksekusi media. |

### 3.5. Kontrak Sinkronisasi Offline Room (`POST /api/v1/sync/offline-batch`)
Agar HP Android tetap dapat mengeksekusi jadwal dan menekan `[Batal]` (auto-reschedule) saat PC lokal mati 3–5 hari penuh:
1. Setiap perubahan offline di Room dicatat ke `PendingSyncEntity` dengan UUID `client_mutation_id` unik (`mutation_type`: `queue_status_update`, `queue_reschedule`, atau `log_create`).
2. Saat terhubung kembali ke FastAPI, Android mengirim hingga 100 mutasi ke `POST /api/v1/sync/offline-batch`.
3. Server memproses berurutan per mutasi dan mengembalikan status per item: `applied`, `duplicate_ignored` (mis. `client_event_id` log sudah pernah masuk), `version_conflict` (klien harus tarik state terbaru lewat `GET /api/v1/queue?updated_since=...`), atau `error`.

### 3.6. Protokol Server-Sent Events (`GET /api/v1/events/stream`)
- **Autentikasi Ketat**: Wajib lewat header `Authorization: Bearer <DEVICE_TOKEN>` (DILARANG mengirim token di query parameter URL agar tidak tercatat di access log proxy/Nginx/Caddy).
- **Framing Kawat SSE**:
  - `id: <event_uuid>` (dipakai klien pada header `Last-Event-ID` saat auto-reconnect)
  - `event: <event_name>`
  - `data: <single_line_json>`
  - `retry: 3000`
  - Heartbeat komentar `: keepalive\n\n` setiap **25 detik** agar koneksi melewati Nginx/Caddy/Tailscale tidak putus.

| Event Name | Payload `data` JSON | Pemicu |
|---|---|---|
| `queue.created` | `{"queue_item_id":"...","target_device_id":"...","status":"scheduled"}` | Single/Batch membuat item baru |
| `queue.updated` | `{"queue_item_id":"...","target_device_id":"...","status":"ready","version":2}` | Perubahan status, edit, atau reschedule |
| `queue.deleted` | `{"queue_item_id":"...","target_device_id":"..."}` | Penghapusan antrean |
| `batch.progress` | `{"batch_id":"...","processed_items":3,"succeeded_items":2,"failed_items":1,"status":"processing"}` | Setiap baris batch selesai diproses |
| `batch.completed` | `{"batch_id":"...","total_items":10,"succeeded_items":9,"failed_items":1,"status":"partial_failed"}` | Seluruh baris batch selesai |
| `log.created` | `{"log_id":"...","device_id":"...","status":"error","step_name":"ATTACH_PRODUCTS"}` | Log baru (memicu badge lonceng) |
| `device.updated` | `{"device_id":"...","is_active":true}` | Pairing atau revoke perangkat |

### 3.7. Matriks Keselarasan Tipe Lintas Lapisan (PostgreSQL ↔ Pydantic/OpenAPI ↔ Kotlin/Room)

| Konsep Data | PostgreSQL (`Docs/03`) | Pydantic / OpenAPI (`openapi.yaml`) | Kotlin / Room (`android/`) |
|---|---|---|---|
| Primary / Foreign Keys | `UUID` | `string (format: uuid)` | `String` (UUID string) |
| Nomor Urut Video | `BIGINT GENERATED ALWAYS AS IDENTITY` | `integer (format: int64)` | `Long` (`sequenceNumber`) |
| Optimistic Version | `INTEGER` (`version`) | `integer` (`>= 1`) | `Int` (`version`) |
| Timestamp Event | `TIMESTAMPTZ` | `string (date-time)` ISO-8601 (`+07:00` / UTC) | `String` ISO-8601 / `Instant` (`Long` epochMs di Room index) |
| Jam Window Harian | `TIME` (`window_start_time`) | `string` (`"HH:MM:SS"` / `"HH:MM"`) | `String` (`"HH:mm"`) / `LocalTime` |
| Array Hashtags | `TEXT[]` | `array<string>` | `List<String>` (Room `@TypeConverter` JSON) |
| Status Antrean | `queue_status` enum | `QueueStatus` (`scheduled`, `downloading`, `ready`, `processing`, `completed`, `failed`, `cancelled`) | `@Serializable enum class QueueStatus` |
| Status Batch / Item | `batch_status` / `batch_item_status` | `BatchStatus` / `BatchItemStatus` | `@Serializable enum class BatchStatus` / `BatchItemStatus` |
| Status Log | `log_status` enum | `LogStatus` (`info`, `success`, `warning`, `error`) | `@Serializable enum class LogStatus` |

---

## 4. Pipeline Anti-Duplikat FFmpeg (Async, Zero-Drift & Concurrency Safe)

Pipeline wajib membuang seluruh metadata TikTok, memvalidasi stream audio opsional (`-map 0:a:0?`), menormalkan HDR 10-bit ke `yuv420p`, mengekstrak thumbnail WebP lokal, serta **menghindari `atempo` yang menyebabkan A/V lip-sync drift** dengan menggantinya memakai mutasi EQ/volume mikro yang menjaga durasi tetap identik:

```python
# app/services/ffmpeg_processor.py
import asyncio
import hashlib
import json
import random
from pathlib import Path

_ffmpeg_semaphore: asyncio.Semaphore | None = None

def get_ffmpeg_semaphore(max_concurrent: int = 1) -> asyncio.Semaphore:
    global _ffmpeg_semaphore
    if _ffmpeg_semaphore is None:
        _ffmpeg_semaphore = asyncio.Semaphore(max_concurrent)
    return _ffmpeg_semaphore

async def _probe_has_audio(input_path: Path) -> bool:
    proc = await asyncio.create_subprocess_exec(
        "ffprobe", "-v", "quiet", "-print_format", "json", "-show_streams", str(input_path),
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=20)
    if proc.returncode != 0:
        raise RuntimeError("ffprobe gagal membaca file video")
    streams = json.loads(stdout.decode("utf-8")).get("streams", [])
    return any(s.get("codec_type") == "audio" for s in streams)

async def process_anti_duplicate(
    input_path: Path,
    output_path: Path,
    thumbnail_path: Path,
    max_concurrent: int = 1,
    timeout_seconds: int = 120,
) -> str:
    """
    Membersihkan metadata TikTok dan menerapkan mutasi mikro imperceptible
    (zero-drift A/V) serta mengekstrak thumbnail WebP lokal.
    """
    has_audio = await _probe_has_audio(input_path)
    gamma_shift = round(random.uniform(0.99, 1.02), 3)
    contrast_shift = round(random.uniform(0.99, 1.02), 3)
    volume_jitter = round(random.uniform(0.985, 1.015), 3)
    eq_gain = round(random.uniform(-0.4, 0.4), 2)
    crf_value = random.choice([21, 22, 23])

    vf_filter = (
        "crop=iw-2:ih-2:1:1,"
        "pad=iw+2:ih+2:1:1:color=black,"
        f"eq=gamma={gamma_shift}:contrast={contrast_shift},"
        "format=yuv420p"
    )
    cmd = [
        "ffmpeg", "-y", "-i", str(input_path),
        "-map_metadata", "-1",
        "-map", "0:v:0",
    ]
    if has_audio:
        cmd.extend(["-map", "0:a:0?"])

    cmd.extend([
        "-vf", vf_filter,
        "-c:v", "libx264", "-preset", "fast", "-crf", str(crf_value),
        "-pix_fmt", "yuv420p", "-threads", "2",
    ])

    if has_audio:
        af_filter = f"volume={volume_jitter},equalizer=f=1000:t=q:w=1:g={eq_gain}"
        cmd.extend(["-af", af_filter, "-c:a", "aac", "-b:a", "128k"])

    cmd.extend(["-movflags", "+faststart", str(output_path)])

    async with get_ffmpeg_semaphore(max_concurrent):
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        _, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout_seconds)
        if proc.returncode != 0:
            raise RuntimeError(f"FFmpeg gagal: {stderr.decode('utf-8', errors='ignore')[-400:]}")

        # Ekstrak thumbnail ringan (~25 KB) dari detik ke-1 (atau awal video)
        thumb_proc = await asyncio.create_subprocess_exec(
            "ffmpeg", "-y", "-ss", "00:00:00.5", "-i", str(output_path),
            "-vframes", "1", "-vf", "scale=480:-2", "-c:v", "libwebp", "-quality", "80",
            str(thumbnail_path),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        await asyncio.wait_for(thumb_proc.communicate(), timeout=20)

    sha256 = hashlib.sha256()
    with open(output_path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            sha256.update(chunk)
    return sha256.hexdigest()
```

---

## 5. Algoritma Penjadwalan Acak Terstratifikasi (`Stratified Random Windowing` Per Perangkat)

Versi yang diperkeras (hardened) dari scheduler anti-bot:
- Terisolasi **per `target_device_id`** (A53 vs A54 masing-masing punya kuota dan cooldown ≥ 45 menit sendiri).
- Memvalidasi `daily_quota > 0` (mencegah `ZeroDivisionError`), kelayakan `(daily_quota - 1) * min_cooldown_minutes < total_window_minutes`, menormalisasi timestamp ke `Asia/Jakarta`, menghitung slot yang **sudah terisi di hari tersebut** agar kuota harian tidak pernah terlampaui, mengunci kandidat tidak melewati `day_end`, dan menyertakan circuit breaker `MAX_SEARCH_DAYS = 365`.

```python
# app/services/scheduler.py
import random
from datetime import datetime, time, timedelta
from zoneinfo import ZoneInfo

WIB = ZoneInfo("Asia/Jakarta")
MAX_SEARCH_DAYS = 365

def _to_wib(dt: datetime) -> datetime:
    if dt.tzinfo is None:
        return dt.replace(tzinfo=WIB)
    return dt.astimezone(WIB)

def generate_random_window_slots(
    item_count: int,
    daily_quota: int,
    window_start: time,
    window_end: time,
    existing_scheduled_timestamps: list[datetime],
    min_cooldown_minutes: int = 45,
    now_wib: datetime | None = None,
) -> list[datetime]:
    """
    Menghasilkan daftar timestamp acak per target_device_id yang tersebar merata
    dalam [window_start, window_end] WIB tanpa melebihi kuota harian dan selalu
    mematuhi jarak cooldown minimum.
    """
    if item_count <= 0:
        return []
    if daily_quota <= 0:
        raise ValueError("daily_quota harus >= 1.")
    if min_cooldown_minutes < 15:
        raise ValueError("min_cooldown_minutes minimal 15 menit (disarankan >= 45 menit).")

    now = _to_wib(now_wib) if now_wib is not None else datetime.now(WIB)
    occupied = sorted(_to_wib(ts) for ts in existing_scheduled_timestamps)

    sample_day = now.date()
    start_sample = datetime.combine(sample_day, window_start, tzinfo=WIB)
    end_sample = datetime.combine(sample_day, window_end, tzinfo=WIB)
    if end_sample <= start_sample:
        raise ValueError("Jam selesai harus lebih besar dari jam mulai.")

    total_window_minutes = int((end_sample - start_sample).total_seconds() // 60)
    if (daily_quota - 1) * min_cooldown_minutes >= total_window_minutes:
        raise ValueError(
            f"Rentang waktu ({total_window_minutes} menit) terlalu sempit untuk "
            f"{daily_quota} video/hari dengan cooldown {min_cooldown_minutes} menit."
        )

    bucket_minutes = total_window_minutes / daily_quota
    safe_margin = min(10, int(bucket_minutes * 0.15))
    results: list[datetime] = []
    current_date = now.date()

    for _ in range(MAX_SEARCH_DAYS):
        if len(results) >= item_count:
            break

        day_start = datetime.combine(current_date, window_start, tzinfo=WIB)
        day_end = datetime.combine(current_date, window_end, tzinfo=WIB)
        day_existing = sum(1 for occ in occupied if occ.date() == current_date)
        remaining_quota_today = max(0, daily_quota - day_existing)

        if remaining_quota_today > 0:
            picked_today = 0
            for bucket_idx in range(daily_quota):
                if len(results) >= item_count or picked_today >= remaining_quota_today:
                    break

                b_start_min = int(bucket_idx * bucket_minutes) + safe_margin
                b_end_min = int((bucket_idx + 1) * bucket_minutes) - safe_margin
                if b_end_min <= b_start_min:
                    b_start_min = int(bucket_idx * bucket_minutes)
                    b_end_min = max(b_start_min, int((bucket_idx + 1) * bucket_minutes) - 1)

                chosen_slot = None
                for _attempt in range(20):
                    rand_min = random.randint(b_start_min, b_end_min)
                    rand_sec = random.randint(5, 54)
                    candidate = day_start + timedelta(minutes=rand_min, seconds=rand_sec)

                    if candidate > day_end:
                        continue
                    if candidate <= now + timedelta(minutes=10):
                        continue
                    conflict = any(
                        abs((candidate - occ).total_seconds()) < (min_cooldown_minutes * 60)
                        for occ in occupied
                    )
                    if not conflict:
                        chosen_slot = candidate
                        break

                if chosen_slot is not None:
                    results.append(chosen_slot)
                    occupied.append(chosen_slot)
                    picked_today += 1

        current_date += timedelta(days=1)

    if len(results) < item_count:
        raise RuntimeError(
            f"Gagal menjadwalkan semua item ({len(results)}/{item_count}) dalam batas {MAX_SEARCH_DAYS} hari."
        )
    return results
```

---

## 6. Hardened `Dockerfile` (Non-Root, `HEALTHCHECK` & Alembic-Ready)

```dockerfile
FROM python:3.11-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    ffmpeg \
    curl \
    && rm -rf /var/lib/apt/lists/*

RUN addgroup --system appgroup && adduser --system --ingroup appgroup appuser

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY alembic.ini .
COPY alembic ./alembic
COPY app ./app

RUN mkdir -p /tmp/shofast_cache && chown -R appuser:appgroup /app /tmp/shofast_cache
USER appuser

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD curl -f http://localhost:8000/health || exit 1

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]
```
