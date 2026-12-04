# 03 — Skema Database & Migrasi PostgreSQL 16+ (ShoFast)

Dokumen ini mendefinisikan skema relasional **PostgreSQL 16+** yang dikelola melalui **SQLAlchemy 2.0 + Alembic** (berjalan di **Managed PostgreSQL** seperti Neon/Railway untuk produksi, serta container `postgres:16-alpine` untuk dev & CI).

> [!IMPORTANT]
> Seluruh akses database dilakukan **secara eksklusif melalui FastAPI Single API** menggunakan autentikasi **Device Token (SHA-256 hash)**. Akses langsung dari klien Android ke database (seperti Supabase BaaS / `anon` key / policy `user_id IS NULL`) **dihapus total** untuk mencegah kebocoran data dan *split-brain*.

---

## 1. Diagram Entitas Relasi (ERD)

```mermaid
erDiagram
    owners {
        uuid id PK
        text display_name
        timestamptz created_at
    }

    devices {
        uuid id PK
        uuid owner_id FK
        text device_name
        text shopee_account_label
        text token_hash UK
        bool is_active
        timestamptz last_seen_at
        timestamptz created_at
    }

    device_settings {
        uuid id PK
        uuid device_id FK
        time window_start_time
        time window_end_time
        int daily_video_quota
        int min_cooldown_minutes
        int auto_retry_max
        bool cleanup_after_post
        text default_ai_style
        timestamptz updated_at
    }

    batch_jobs {
        uuid id PK
        uuid owner_id FK
        uuid target_device_id FK
        int total_items
        int processed_items
        int succeeded_items
        int failed_items
        batch_status status
        int daily_quota
        time window_start
        time window_end
        int min_cooldown_minutes
        text global_keywords
        timestamptz created_at
        timestamptz updated_at
    }

    batch_job_items {
        uuid id PK
        uuid batch_id FK
        int line_number
        text raw_line
        batch_item_status status
        uuid queue_item_id FK
        text error_message
        timestamptz created_at
        timestamptz updated_at
    }

    queue_items {
        uuid id PK
        bigint sequence_number
        uuid owner_id FK
        uuid target_device_id FK
        uuid batch_id FK
        text tiktok_url
        text tiktok_video_id
        text tiktok_author
        text video_title
        int video_duration_sec
        bigint video_size_bytes
        text thumbnail_task_id
        text backend_task_id
        text processed_download_url
        text local_file_path
        text file_hash_sha256
        text caption_text
        text_arr hashtags
        bool is_immediate
        timestamptz scheduled_at
        timestamptz posted_at
        timestamptz claim_expires_at
        timestamptz cache_expires_at
        queue_status status
        int retry_count
        int version
        text error_message
        timestamptz created_at
        timestamptz updated_at
    }

    queue_item_products {
        uuid id PK
        uuid queue_item_id FK
        text shopee_url
        text resolved_url
        text shop_id
        text item_id
        text product_name
        bigint price
        bigint original_price
        numeric commission_rate
        text thumbnail_url
        int sort_order
        timestamptz created_at
    }

    automation_logs {
        uuid id PK
        uuid client_event_id UK
        uuid device_id FK
        uuid queue_item_id FK
        text step_name
        log_status status
        text message
        text debug_node_dump
        bool is_read
        timestamptz acknowledged_at
        timestamptz created_at
    }

    owners ||--o{ devices : owns
    devices ||--|| device_settings : configures
    devices ||--o{ batch_jobs : targets
    batch_jobs ||--o{ batch_job_items : tracks_lines
    batch_jobs ||--o{ queue_items : produces
    devices ||--o{ queue_items : executes
    queue_items ||--o{ queue_item_products : tags_1_to_6
    queue_items ||--o{ automation_logs : records
    devices ||--o{ automation_logs : emits
```

---

## 2. Skema DDL SQL Referensi (Diimplementasikan via Migrasi Alembic `0001_initial_schema.py`)

```sql
-- =========================================================================
-- 1. EXTENSIONS & ENUM TYPES
-- =========================================================================
CREATE EXTENSION IF NOT EXISTS "pgcrypto";

DO $$ BEGIN
    CREATE TYPE queue_status AS ENUM (
        'scheduled',    -- Menunggu pre-download atau menunggu jadwal tayang
        'downloading',  -- Android sedang mengunduh MP4 ke app-private staging
        'ready',        -- MP4 sudah ada di staging HP, siap dieksekusi
        'processing',   -- Sedang dieksekusi di aplikasi Shopee
        'completed',    -- Berhasil tayang + >=1 keranjang tersemat + file lokal dihapus
        'failed',       -- Gagal setelah melewati batas auto_retry_max atau Captcha abort
        'cancelled'     -- Dibatalkan secara manual dari QueueScreen
    );
EXCEPTION
    WHEN duplicate_object THEN null;
END $$;

DO $$ BEGIN
    CREATE TYPE batch_status AS ENUM (
        'pending',
        'processing',
        'completed',
        'partial_failed',
        'failed'
    );
EXCEPTION
    WHEN duplicate_object THEN null;
END $$;

DO $$ BEGIN
    CREATE TYPE batch_item_status AS ENUM (
        'pending',
        'processing',
        'succeeded',
        'failed'
    );
EXCEPTION
    WHEN duplicate_object THEN null;
END $$;

DO $$ BEGIN
    CREATE TYPE log_status AS ENUM ('info', 'success', 'warning', 'error');
EXCEPTION
    WHEN duplicate_object THEN null;
END $$;

-- =========================================================================
-- 2. TABLES (8 TABEL UTAMA MULTI-PERANGKAT)
-- =========================================================================

-- Identitas pemilik (menyiapkan struktur bersih bila suatu saat ekspansi multi-user)
CREATE TABLE IF NOT EXISTS public.owners (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    display_name TEXT NOT NULL DEFAULT 'Owner',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Daftar HP eksekutor terpairing (mis. Samsung A53 = Akun 1, Samsung A54 = Akun 2)
CREATE TABLE IF NOT EXISTS public.devices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id UUID NOT NULL REFERENCES public.owners(id) ON DELETE CASCADE,
    device_name TEXT NOT NULL,                  -- contoh: 'Samsung A53', 'Samsung A54'
    shopee_account_label TEXT NOT NULL DEFAULT '',
    token_hash TEXT NOT NULL UNIQUE,            -- SHA-256 hex digest dari 256-bit Device Token
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    last_seen_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Pengaturan jadwal & anti-bot terisolasi per perangkat/akun Shopee
CREATE TABLE IF NOT EXISTS public.device_settings (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id UUID NOT NULL UNIQUE REFERENCES public.devices(id) ON DELETE CASCADE,
    window_start_time TIME NOT NULL DEFAULT '09:00:00',
    window_end_time TIME NOT NULL DEFAULT '17:00:00',
    daily_video_quota INTEGER NOT NULL DEFAULT 5 CHECK (daily_video_quota BETWEEN 1 AND 30),
    min_cooldown_minutes INTEGER NOT NULL DEFAULT 45 CHECK (min_cooldown_minutes BETWEEN 15 AND 720),
    auto_retry_max INTEGER NOT NULL DEFAULT 2 CHECK (auto_retry_max BETWEEN 0 AND 5),
    cleanup_after_post BOOLEAN NOT NULL DEFAULT TRUE,
    default_ai_style TEXT NOT NULL DEFAULT 'racun shopee, singkat, hook kuat, emoji secukupnya',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_device_settings_window CHECK (window_end_time > window_start_time)
);

-- Header import masal dari Batch Ingestion Page (terikat ke target_device_id)
CREATE TABLE IF NOT EXISTS public.batch_jobs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id UUID NOT NULL REFERENCES public.owners(id) ON DELETE CASCADE,
    target_device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE CASCADE,
    total_items INTEGER NOT NULL DEFAULT 0 CHECK (total_items BETWEEN 0 AND 50),
    processed_items INTEGER NOT NULL DEFAULT 0,
    succeeded_items INTEGER NOT NULL DEFAULT 0,
    failed_items INTEGER NOT NULL DEFAULT 0,
    status batch_status NOT NULL DEFAULT 'pending',
    daily_quota INTEGER NOT NULL CHECK (daily_quota BETWEEN 1 AND 30),
    window_start TIME NOT NULL,
    window_end TIME NOT NULL,
    min_cooldown_minutes INTEGER NOT NULL DEFAULT 45 CHECK (min_cooldown_minutes BETWEEN 15 AND 720),
    global_keywords TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_batch_jobs_window CHECK (window_end > window_start)
);

-- Status per baris batch agar crash-recoverable & mendukung retry-failed-lines
CREATE TABLE IF NOT EXISTS public.batch_job_items (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    batch_id UUID NOT NULL REFERENCES public.batch_jobs(id) ON DELETE CASCADE,
    line_number INTEGER NOT NULL CHECK (line_number >= 1),
    raw_line TEXT NOT NULL,
    status batch_item_status NOT NULL DEFAULT 'pending',
    queue_item_id UUID,                         -- Diisi setelah item antrean berhasil dibuat
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_batch_job_items_line UNIQUE (batch_id, line_number)
);

-- Antrean utama video yang akan & sudah diposting ke Shopee Video
CREATE TABLE IF NOT EXISTS public.queue_items (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    sequence_number BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    owner_id UUID NOT NULL REFERENCES public.owners(id) ON DELETE CASCADE,
    target_device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE CASCADE,
    batch_id UUID REFERENCES public.batch_jobs(id) ON DELETE SET NULL,

    -- Metadata Video TikTok
    tiktok_url TEXT NOT NULL,
    tiktok_video_id TEXT,
    tiktok_author TEXT,
    video_title TEXT NOT NULL,
    video_duration_sec INTEGER NOT NULL DEFAULT 0 CHECK (video_duration_sec >= 0),
    video_size_bytes BIGINT NOT NULL DEFAULT 0 CHECK (video_size_bytes >= 0),
    thumbnail_task_id TEXT,              -- ID thumbnail lokal (/api/v1/thumbnails/{task_id})

    -- Manajemen File Video
    backend_task_id TEXT,                -- ID cache file hasil FFmpeg di FastAPI (>=128-bit)
    processed_download_url TEXT,
    local_file_path TEXT,                -- Path app-private staging di HP
    file_hash_sha256 TEXT,               -- Verifikasi integritas & bukti keunikan anti-duplikat

    -- Konten Postingan Shopee Video
    caption_text TEXT NOT NULL DEFAULT '',
    hashtags TEXT[] NOT NULL DEFAULT '{}',

    -- Penjadwalan & Eksekusi
    is_immediate BOOLEAN NOT NULL DEFAULT FALSE,
    scheduled_at TIMESTAMPTZ NOT NULL,
    posted_at TIMESTAMPTZ,
    claim_expires_at TIMESTAMPTZ,        -- Lease timestamp untuk atomic claim & recovery
    cache_expires_at TIMESTAMPTZ,        -- TTL dinamis max(24h, scheduled_at + 6h)
    status queue_status NOT NULL DEFAULT 'scheduled',
    retry_count INTEGER NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    error_message TEXT,

    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.batch_job_items
    ADD CONSTRAINT fk_batch_job_items_queue_item
    FOREIGN KEY (queue_item_id) REFERENCES public.queue_items(id) ON DELETE SET NULL;

-- Produk Affiliate yang disematkan ke video (ketat 1 sampai 6 produk per queue_item)
CREATE TABLE IF NOT EXISTS public.queue_item_products (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    queue_item_id UUID NOT NULL REFERENCES public.queue_items(id) ON DELETE CASCADE,
    shopee_url TEXT NOT NULL,
    resolved_url TEXT,
    shop_id TEXT,
    item_id TEXT,
    product_name TEXT NOT NULL,
    price BIGINT DEFAULT 0,
    original_price BIGINT DEFAULT 0,
    commission_rate NUMERIC(5,2) DEFAULT 0.00,
    thumbnail_url TEXT,
    sort_order INTEGER NOT NULL DEFAULT 1 CHECK (sort_order BETWEEN 1 AND 6),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_queue_item_products_order UNIQUE (queue_item_id, sort_order)
);

-- Log detail per langkah Accessibility Service & Aktivitas Terakhir
CREATE TABLE IF NOT EXISTS public.automation_logs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_event_id UUID UNIQUE,         -- Idempotency key untuk sinkronisasi offline Room
    device_id UUID REFERENCES public.devices(id) ON DELETE CASCADE,
    queue_item_id UUID REFERENCES public.queue_items(id) ON DELETE CASCADE,
    step_name TEXT NOT NULL,             -- misal: 'LAUNCH_SHOPEE', 'ATTACH_PRODUCT', 'CLICK_POST'
    status log_status NOT NULL DEFAULT 'info',
    message TEXT NOT NULL,
    debug_node_dump TEXT CHECK (debug_node_dump IS NULL OR char_length(debug_node_dump) <= 4096), -- Wajib ter-redaksi PII (maks 4 KB)
    is_read BOOLEAN NOT NULL DEFAULT FALSE,
    acknowledged_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- =========================================================================
-- 3. INDEXES
-- =========================================================================
CREATE INDEX IF NOT EXISTS idx_queue_items_device_status_schedule
    ON public.queue_items (target_device_id, status, scheduled_at ASC);

CREATE INDEX IF NOT EXISTS idx_queue_items_device_updated
    ON public.queue_items (target_device_id, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_queue_items_cache_expires
    ON public.queue_items (cache_expires_at)
    WHERE backend_task_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_queue_items_device_tiktok_id
    ON public.queue_items (target_device_id, tiktok_video_id);

CREATE INDEX IF NOT EXISTS idx_queue_items_scheduled_date
    ON public.queue_items (scheduled_at);

CREATE INDEX IF NOT EXISTS idx_queue_item_products_parent
    ON public.queue_item_products (queue_item_id, sort_order);

CREATE INDEX IF NOT EXISTS idx_automation_logs_device_unread
    ON public.automation_logs (device_id, is_read, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_batch_job_items_batch_status
    ON public.batch_job_items (batch_id, status, line_number);

-- =========================================================================
-- 4. TRIGGERS (Auto-update updated_at & optimistic locking version)
-- =========================================================================
CREATE OR REPLACE FUNCTION public.set_updated_at()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION public.bump_queue_item_version()
RETURNS TRIGGER AS $$
BEGIN
    NEW.version = OLD.version + 1;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_queue_items_updated_at ON public.queue_items;
CREATE TRIGGER trg_queue_items_updated_at
    BEFORE UPDATE ON public.queue_items
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

DROP TRIGGER IF EXISTS trg_queue_items_bump_version ON public.queue_items;
CREATE TRIGGER trg_queue_items_bump_version
    BEFORE UPDATE ON public.queue_items
    FOR EACH ROW EXECUTE FUNCTION public.bump_queue_item_version();

DROP TRIGGER IF EXISTS trg_device_settings_updated_at ON public.device_settings;
CREATE TRIGGER trg_device_settings_updated_at
    BEFORE UPDATE ON public.device_settings
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

DROP TRIGGER IF EXISTS trg_batch_jobs_updated_at ON public.batch_jobs;
CREATE TRIGGER trg_batch_jobs_updated_at
    BEFORE UPDATE ON public.batch_jobs
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

DROP TRIGGER IF EXISTS trg_batch_job_items_updated_at ON public.batch_job_items;
CREATE TRIGGER trg_batch_job_items_updated_at
    BEFORE UPDATE ON public.batch_job_items
    FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();
```

---

## 3. View & Query Statistik Produktivitas (WIB Timezone-Safe)

Perhitungan produktivitas harian dijalankan di service layer FastAPI (`GET /api/v1/analytics/today`) atau melalui View dengan `security_invoker = true` dan konversi eksplisit `(q.posted_at AT TIME ZONE 'Asia/Jakarta')::date` agar postingan pukul `00:00–06:59 WIB` tidak pernah salah tanggal akibat sesi DB UTC:

```sql
CREATE OR REPLACE VIEW public.v_posting_productivity_today
WITH (security_invoker = true) AS
SELECT
    q.target_device_id,
    COUNT(*) FILTER (
        WHERE q.status = 'completed'
          AND (q.posted_at AT TIME ZONE 'Asia/Jakarta')::date = (NOW() AT TIME ZONE 'Asia/Jakarta')::date
    ) AS posted_today,
    COUNT(*) FILTER (WHERE q.status IN ('scheduled', 'downloading', 'ready')) AS pending_queue,
    COUNT(*) FILTER (WHERE q.status = 'failed') AS failed_count,
    COALESCE(
        ROUND(
            (COUNT(*) FILTER (WHERE q.status = 'completed')::NUMERIC /
            NULLIF(COUNT(*) FILTER (WHERE q.status IN ('completed', 'failed')), 0)) * 100, 1
        ),
        100.0
    ) AS success_rate_percent,
    (
        SELECT COUNT(*)
        FROM public.queue_item_products p
        JOIN public.queue_items q2 ON q2.id = p.queue_item_id
        WHERE q2.target_device_id = q.target_device_id
          AND q2.status = 'completed'
          AND (q2.posted_at AT TIME ZONE 'Asia/Jakarta')::date = (NOW() AT TIME ZONE 'Asia/Jakarta')::date
    ) AS affiliate_carts_tagged_today
FROM public.queue_items q
GROUP BY q.target_device_id;
```
