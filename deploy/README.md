# ShoFast VPS Linux 24/7 Production Deployment & Migration Guide

Folder ini berisi paket operasional produksi siap pakai untuk migrasi backend **ShoFast** dari PC Windows lokal ke **VPS Linux 24/7** (mis. Ubuntu 22.04/24.04) dengan Auto-HTTPS **Caddy**, image container resmi dari **GHCR**, backup PostgreSQL otomatis, dan pembaruan cepat `yt-dlp` tanpa rebuild.

---

## 1. Arsitektur Keamanan Jaringan Produksi

- **Port Publik yang Dibuka**: **HANYA** `80/tcp`, `443/tcp`, `443/udp` (Caddy HTTPS) dan `22/tcp` (SSH key-only).
- **Port FastAPI (`8000`) & PostgreSQL (`5432`)**: **TIDAK PERNAH** diekspos ke host publik (`0.0.0.0`); seluruh komunikasi `caddy -> api (-> postgres)` terisolasi di internal Docker bridge network `shofast_internal` (`172.28.0.0/24`).
- **Reverse Proxy Trust**: `FORWARDED_ALLOW_IPS=172.28.0.0/24,127.0.0.1` membatasi kepercayaan header `X-Forwarded-For` / `X-Forwarded-Proto` hanya dari container Caddy internal.
- **SSE Unbuffered Streaming**: `deploy/Caddyfile` mematikan kompresi dan menyetel `flush_interval -1` khusus rute `/api/v1/events/*` agar *Server-Sent Events* mengalir real-time tanpa buffering.
- **Production Guardrails di FastAPI (`APP_ENV=production`)**:
  - Endpoint `/docs`, `/redoc`, dan `/openapi.json` otomatis dinonaktifkan (`404`).
  - `BASE_PUBLIC_URL` wajib `https://` publik atau Tailscale MagicDNS (URL default LAN `http://192.168.1.10:8000` ditolak saat startup).
  - `ADMIN_BOOTSTRAP_KEY` & `MEDIA_SIGNING_SECRET` wajib ≥ 32 karakter acak dan non-default.

---

## 2. Konfigurasi Firewall UFW & Prasyarat VPS

```bash
# 1. Install Docker Engine & Compose Plugin (Ubuntu 22.04/24.04)
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker "$USER"

# 2. Konfigurasi UFW Firewall (hanya SSH + HTTP/HTTPS untuk Caddy ACME)
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow 22/tcp comment 'SSH'
sudo ufw allow 80/tcp comment 'Caddy ACME HTTP-01'
sudo ufw allow 443/tcp comment 'Caddy HTTPS'
sudo ufw allow 443/udp comment 'Caddy HTTP/3'
sudo ufw enable
sudo ufw status verbose
```

Pastikan DNS **A Record** domain Anda (mis. `api.domainmu.com`) sudah diarahkan ke IP publik VPS sebelum menyalakan Caddy.

---

## 3. Setup Environment & Menjalankan Stack Produksi

```bash
git clone https://github.com/alzahraramadhani/ShoFast.git /opt/shofast
cd /opt/shofast/deploy
cp .env.example .env
chmod 600 .env
```

Edit `deploy/.env`:
1. Set `SHOFAST_IMAGE_TAG` sesuai tag rilis SemVer (mis. `1.0.0`).
2. Set `SHOFAST_DOMAIN=api.domainmu.com` dan `CADDY_ACME_EMAIL=email@domainmu.com`.
3. Set `BASE_PUBLIC_URL=https://api.domainmu.com` dan `CORS_ALLOW_ORIGINS=https://api.domainmu.com`.
4. Isi `DATABASE_URL` dengan connection string **Managed PostgreSQL** Anda (Neon/Railway dengan `?sslmode=require`) yang sama dengan yang dipakai saat di PC lokal — sehingga seluruh antrean, perangkat A53/A54, dan Device Token langsung terbawa tanpa kehilangan data!
5. Generate secret kuat:
   ```bash
   openssl rand -hex 32   # pakai untuk ADMIN_BOOTSTRAP_KEY
   openssl rand -hex 32   # pakai untuk MEDIA_SIGNING_SECRET
   ```
6. Isi `GEMINI_API_KEY` (default model: `gemini-3.5-flash-lite`).

### Menjalankan Stack

- **Mode Utama (Managed PostgreSQL — Direkomendasikan):**
  ```bash
  docker compose -f deploy/docker-compose.prod.yml pull
  docker compose -f deploy/docker-compose.prod.yml up -d
  ```
- **Mode Opsional (Self-Hosted `postgres:16-alpine` Internal-Only):**
  ```bash
  docker compose -f deploy/docker-compose.prod.yml --profile local-postgres pull
  docker compose -f deploy/docker-compose.prod.yml --profile local-postgres up -d
  ```

### Verifikasi Pasca-Deploy

```bash
curl -fsS https://api.domainmu.com/health
curl -fsS https://api.domainmu.com/health/ready
# Pastikan Swagger/OpenAPI tidak terekspos di produksi (wajib 404)
curl -s -o /dev/null -w "%{http_code}\n" https://api.domainmu.com/docs
# Pastikan port 8000 & 5432 tidak listening di publik
ss -tulpn | grep -E ':8000|:5432' || echo "OK: internal only"
```

---

## 4. Backup Harian PostgreSQL & Maintenance `yt-dlp`

Beri izin eksekusi pada skrip ops:
```bash
chmod +x /opt/shofast/deploy/backup_pg.sh /opt/shofast/deploy/update_ytdlp.sh
```

### Backup Harian (`backup_pg.sh`)
- Mendukung Managed PostgreSQL (`DATABASE_URL` TLS) maupun `--local-postgres`.
- Menyimpan arsip terkompresi `.sql.gz` (izin `0600`) + checksum `.sha256` di `/var/backups/shofast` dengan retensi 14 hari.
```bash
/opt/shofast/deploy/backup_pg.sh
```

### Update Cepat `yt-dlp` (`update_ytdlp.sh`)
TikTok sering mengubah format ekstraktor. Container backend menjalankan user non-root `appuser` dengan volume writable `PYTHONPATH=/app/ytdlp_override`:
- **Hot-update instan (tanpa rebuild image):**
  ```bash
  /opt/shofast/deploy/update_ytdlp.sh
  ```
- **Rollback ke versi pinned bawaan image:**
  ```bash
  /opt/shofast/deploy/update_ytdlp.sh --rollback-override
  ```
- **Update penuh dari image GHCR terbaru + bersihkan override:**
  ```bash
  /opt/shofast/deploy/update_ytdlp.sh --image --clear-override
  ```

### Contoh Cron (`crontab -e`)
```cron
# Backup PostgreSQL setiap hari pukul 03:00 WIB (20:00 UTC)
0 20 * * * /opt/shofast/deploy/backup_pg.sh >> /var/log/shofast-backup.log 2>&1

# Hot-update yt-dlp mingguan (Minggu 04:00 WIB / Sabtu 21:00 UTC)
0 21 * * 6 /opt/shofast/deploy/update_ytdlp.sh >> /var/log/shofast-ytdlp.log 2>&1
```

### Mengatasi Rate-Limit IP Datacenter VPS (`YTDLP_PROXY`)
Jika IP datacenter VPS dibatasi oleh TikTok:
1. Isi `YTDLP_PROXY=socks5://user:pass@proxy-host:port` (atau arahkan lewat Tailscale Exit Node rumah) di `deploy/.env`.
2. Recreate container API:
   ```bash
   docker compose -f deploy/docker-compose.prod.yml up -d --no-deps api
   ```

---

## 5. Migrasi Android Base URL Tanpa Recompile (Samsung A53 & A54)

Setelah VPS HTTPS aktif dengan database Managed PostgreSQL yang sama, Anda **tidak perlu** membangun ulang APK atau membuat ulang Device Token:

1. Buka aplikasi **ShoFast** di **Samsung Galaxy A53** (dan ulangi di **Samsung Galaxy A54**).
2. Ketuk ikon **Pengaturan Server** (gear/pairing dialog) di Top Bar.
3. Ubah **Server Base URL** dari alamat lokal (`https://<pc>.tailnet.ts.net` / `http://<pc>.local:8000`) menjadi **`https://api.domainmu.com`**.
4. Biarkan **Device Token (256-bit)** tetap sama.
5. Aktifkan sakelar **Mode Produksi Ketat (Wajib HTTPS)**.
6. Ketuk **Test Koneksi & Simpan** → pastikan muncul status hijau `Terhubung sebagai Samsung A53 (Akun 1)` / `Samsung A54 (Akun 2)`.
7. Antrean lokal Room, staging MP4, dan ExactAlarm akan otomatis melanjutkan sinkronisasi ke VPS 24/7.
