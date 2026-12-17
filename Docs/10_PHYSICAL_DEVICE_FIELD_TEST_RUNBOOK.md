# 10 — Samsung Galaxy A53 & A54 Physical Device Field-Test Runbook (Micro-Step 8.1)

Dokumen ini adalah panduan operasional uji lapangan fisik (**Micro-Step `8.1`**) pada dua perangkat nyata **Samsung Galaxy A53 (Akun Shopee 1)** dan **Samsung Galaxy A54 (Akun Shopee 2)** sebelum menandai `8.1` selesai dan menerbitkan tag rilis `v1.0.0` (atau pre-release `v1.0.0-rc.1`).

Gunakan skrip pendamping [`scripts/a53_a54_field_test_helper.ps1`](../scripts/a53_a54_field_test_helper.ps1) dari Windows PowerShell untuk instalasi APK, pengecekan izin OneUI, pemicu **Live Shopee Node Inspector**, dan verifikasi alarm/staging via ADB.

---

## 1. Prasyarat Sebelum Uji Lapangan

### 1.1. Backend FastAPI & Konektivitas Jaringan
- Jalankan backend FastAPI (`backend/docker-compose.yml` di PC Windows lokal atau `deploy/docker-compose.prod.yml` di VPS HTTPS).
- **Kebijakan Konektivitas Release APK**:
  - **Debug APK (`assembleDebug`)**: mendukung HTTP pada IP LAN lokal (`http://192.168.x.x:8000`) untuk kalibrasi cepat & akses **Live Node Inspector** (`BuildConfig.DEBUG`).
  - **Release APK (`assembleRelease`)**: memberlakukan `cleartextTrafficPermitted="false"` ketat pada IP mentah (`192.168.x.x` / `100.x.x.x` ditolak). Gunakan:
    - **Bulan 1–3 (PC Windows lokal)**: **Tailscale Serve HTTPS (`https://<pc>.tailnet.ts.net`)**, Tailscale MagicDNS (`http://<pc>.tailnet.ts.net:8000`), atau mDNS (`http://<pc>.local:8000`).
    - **Bulan ke-3+ (VPS Linux 24/7)**: **`https://api.domainmu.com`** (Caddy Auto-HTTPS) dengan sakelar **Mode Produksi Ketat (Wajib HTTPS)** aktif.
- Pair kedua HP menggunakan endpoint `POST /api/v1/devices/pair` (`X-Admin-Bootstrap-Key`):
  - **HP 1**: `device_name = "Samsung A53"`, `shopee_account_label = "Akun 1"`
  - **HP 2**: `device_name = "Samsung A54"`, `shopee_account_label = "Akun 2"`

### 1.2. Checklist Wajib Samsung OneUI (Android 13–15) di A53 & A54
Lakukan pada **kedua HP** setelah instalasi APK:
1. **Allow Restricted Settings (Android 13+ Sideload)**:
   - Buka *Settings → Apps → ShoFast → ketuk menu `⋮` (kanan atas) → Allow restricted settings* (verifikasi PIN/Sidik Jari).
2. **Aktifkan 5 Izin Inti** (verifikasi lewat tombol `Cek Izin >` di `HomeScreen` hingga seluruh status hijau):
   - **Accessibility Service**: *Settings → Accessibility → Installed apps → ShoFast Autopilot → ON*.
   - **Overlay (`SYSTEM_ALERT_WINDOW`)**: *Appear on top → Allow*.
   - **Exact Alarm (`SCHEDULE_EXACT_ALARM`)**: *Alarms & reminders → Allow*.
   - **Battery Unrestricted**: *App info → Battery → Unrestricted* **dan** pastikan `ShoFast` **tidak berada** di *Device Care → Battery → Background usage limits → Sleeping apps / Deep sleeping apps*.
   - **Notifications (`POST_NOTIFICATIONS`)**: *Allow* (termasuk channel Heads-Up prioritas tinggi untuk Unlock Keyguard & Captcha Alert).
3. Verifikasi cepat via ADB:
   ```powershell
   .\scripts\a53_a54_field_test_helper.ps1 -Action devices
   .\scripts\a53_a54_field_test_helper.ps1 -Action check-permissions -Serial <SERIAL_A53>
   .\scripts\a53_a54_field_test_helper.ps1 -Action check-permissions -Serial <SERIAL_A54>
   ```

### 1.3. Kalibrasi Selector Shopee Indonesia (`com.shopee.id`) dengan Live Node Inspector
Sebelum menjalankan skenario upload pertama (gunakan **Debug APK** terlebih dahulu):
1. Pastikan aplikasi `com.shopee.id` menggunakan **Bahasa Indonesia** dan sudah login pada akun Shopee Affiliate masing-masing HP.
2. Buka layar Shopee Video (Beranda → Tab Video → Tombol `+` → Galeri → Editor → Caption → Tambah Produk → Halaman Posting).
3. Pada setiap layar penting, jalankan pemicu Node Inspector (pilih salah satu):
   - **Tanpa kabel USB**: buka `PermissionCheckerDialog` di ShoFast → tekan tombol debug **Live Node Inspector** → berpindah ke layar Shopee.
   - **Via USB ADB**:
     ```powershell
     .\scripts\a53_a54_field_test_helper.ps1 -Action inspect -Serial <SERIAL_A53>
     ```
4. Buka `HomeScreen → Semua Log` (`AllLogsSheet`) atau `GET /api/v1/logs` untuk memeriksa hasil `LIVE_NODE_INSPECTOR` (`<= 4 KB`, ter-redaksi PII).
5. Jika ada label tombol/resource ID `com.shopee.id` yang bergeser pada versi Shopee terbaru, perbarui [`ShopeeSelectorRegistry.kt`](../android/app/src/main/java/com/shofast/app/domain/accessibility/ShopeeSelectorRegistry.kt), jalankan `./gradlew testDebugUnitTest`, lalu lanjut ke 9 skenario di bawah.

---

## 2. Matriks Uji Fisik 9 Skenario (Micro-Step 8.1)

Catat hasil setiap skenario pada tabel Sign-Off di Bagian 4. Jangan lanjut ke rilis `v1.0.0` jika ada skenario yang berstatus `FAIL`.

### Skenario 1 — Layar Terkunci PIN/Sidik Jari → Notif Unlock → `ACTION_USER_PRESENT` → Overlay 10d
- **Perangkat**: Samsung A53
- **Prasyarat**: 1 item antrean `ready` (MP4 sudah terunduh di staging) dijadwalkan ±2 menit dari sekarang; kunci layar HP (PIN/Sidik Jari aktif, layar mati).
- **Langkah**:
  1. Tunggu hingga waktu `ExactAlarm` berbunyi saat HP dalam keadaan terkunci.
  2. Verifikasi muncul notifikasi prioritas tinggi *"Waktunya Posting Video #N — Buka kunci layar untuk memulai"*.
  3. Buka kunci layar HP dalam grace window (< 10 menit).
- **Kriteria Lulus**:
  - Tidak ada upaya klik buta di atas lock screen.
  - Segera setelah `ACTION_USER_PRESENT`, `OverlayCountdownManager` menampilkan countdown 10 detik.
  - Uji tambahan (opsional): biarkan terkunci > 10 menit → verifikasi jadwal masuk Auto-Retry aman tanpa crash.

### Skenario 2 — Tombol `[Tunda 5 Menit]` dengan Jitter
- **Perangkat**: Samsung A53
- **Langkah**:
  1. Saat Overlay Countdown 10 detik tampil (dari Skenario 1 atau tombol `Jalankan Manual`), ketuk **`[Tunda 5 Menit]`**.
  2. Jalankan `.\scripts\a53_a54_field_test_helper.ps1 -Action check-alarms -Serial <SERIAL_A53>`.
- **Kriteria Lulus**:
  - Overlay langsung tertutup bersih tanpa kebocoran view.
  - Alarm baru terpasang di sekitar `+5 menit` + jitter acak (tidak tepat `00` detik).
  - File MP4 staging tetap tersimpan dan item tetap `ready`.

### Skenario 3 — Tombol `[Batal]` → Auto-Reschedule & Staging MP4 Tetap Utuh
- **Perangkat**: Samsung A53
- **Langkah**:
  1. Picu Overlay Countdown 10 detik, lalu ketuk **`[Batal]`**.
  2. Cek daftar antrean di `QueueScreen` dan jalankan:
     ```powershell
     .\scripts\a53_a54_field_test_helper.ps1 -Action check-staging -Serial <SERIAL_A53>
     .\scripts\a53_a54_field_test_helper.ps1 -Action check-alarms -Serial <SERIAL_A53>
     ```
- **Kriteria Lulus**:
  - Item **TIDAK** berubah menjadi `cancelled`; jadwal otomatis bergeser ke slot acak baru (hari ini atau besok sesuai kuota & cooldown ≥ 45m).
  - File MP4 di app-private staging (`files/Movies/staging`) **tetap utuh** (tidak dihapus).
  - Tidak ada file yatim di galeri publik `Movies/ShoFast`.

### Skenario 4 — Upload 1 Produk *Posting Langsung Sekarang*
- **Perangkat**: Samsung A53 (Akun 1)
- **Langkah**:
  1. Buka `StudioScreen`, pilih target **Samsung A53**, fetch 1 link TikTok valid, generate AI caption (`gemini-3.5-flash-lite`), tambahkan **1 produk affiliate valid**, aktifkan **`Posting Langsung Sekarang`**, dan simpan.
  2. Biarkan countdown 10 detik selesai (atau tekan `[Jalan Sekarang]`) tanpa menyentuh layar.
- **Kriteria Lulus**:
  - JIT MediaStore Publish berjalan T-3 detik sebelum `com.shopee.id` dibuka; video muncul sebagai item #1 di Galeri.
  - Mini Floating HUD menampilkan progres `1/7` hingga `7/7`; jeda setiap aksi terasa manusiawi (1.8–4.2 detik).
  - Pada `STATE_6`, toggle share WA/IG/FB dipastikan `OFF`.
  - Video terunggah ke Shopee Video dengan 1 keranjang affiliate aktif, status berubah `completed`, dan MP4 di MediaStore + staging **langsung terhapus bersih**.

### Skenario 5 — Batch 6 Produk dengan 1 Produk Simulasi OOS / Tidak Ditemukan (Partial-Failure Policy)
- **Perangkat**: Samsung A53 atau A54
- **Langkah**:
  1. Di `BatchScreen` (atau `StudioScreen`), buat item dengan **6 produk**: 5 produk affiliate aktif + **1 produk sengaja tidak tersedia/OOS/keyword tidak ditemukan**.
  2. Eksekusi autopilot sampai selesai.
- **Kriteria Lulus**:
  - Pada `STATE_5`, sistem menyematkan 5 produk yang berhasil, mencatat log berstatus **`warning`** untuk 1 produk yang gagal, dan **tetap melanjutkan posting** (karena ≥ 1 produk berhasil).
  - Uji negatif (jika sempat): item dengan **1 produk yang seluruhnya gagal** (0 berhasil) wajib **membatalkan upload** (tidak pernah tayang tanpa keranjang affiliate).

### Skenario 6 — Ketahanan Offline Penuh (PC Windows Dimatikan → Eksekusi Room → Sync Otomatis)
- **Perangkat**: Samsung A53
- **Langkah**:
  1. Buat dan pre-download 1 antrean terjadwal (pastikan pill status di Home/Queue sudah **`• Siap Tayang`**).
  2. **Matikan server backend / PC Windows lokal** (verifikasi `GET /health` tidak dapat diakses dari HP).
  3. Tunggu jadwal berbunyi dan biarkan autopilot menyelesaikan upload 100% offline dari Room + staging lokal.
  4. **Nyalakan kembali PC Windows / backend FastAPI** dan buka ShoFast (atau tunggu sync periodik).
- **Kriteria Lulus**:
  - Upload tetap sukses walau PC mati total.
  - Mutasi status `completed` + `automation_logs` tersimpan di `PendingSyncEntity` Room dan **otomatis tersinkronisasi idempoten** ke PostgreSQL saat backend kembali online (`POST /api/v1/sync/offline-batch`).

### Skenario 7 — Reboot HP → `BootCompletedReceiver` Memulihkan `ExactAlarm`
- **Perangkat**: Samsung A53
- **Langkah**:
  1. Pastikan minimal 1 item `ready` terjadwal pada jam mendatang.
  2. **Restart (Reboot)** HP Samsung A53 sepenuhnya dan buka kunci layar setelah boot.
  3. Tunggu 15–30 detik, lalu jalankan:
     ```powershell
     .\scripts\a53_a54_field_test_helper.ps1 -Action check-alarms -Serial <SERIAL_A53>
     ```
- **Kriteria Lulus**:
  - `BootCompletedReceiver` otomatis memasang ulang `ExactAlarm` dari Room DB tanpa perlu membuka aplikasi ShoFast terlebih dahulu.

### Skenario 8 — Isolasi Multi-Perangkat (Samsung A53 vs Samsung A54)
- **Perangkat**: Samsung A53 (Akun 1) & Samsung A54 (Akun 2) bersamaan
- **Langkah**:
  1. Dari A53, buat 1 jadwal dengan target **Samsung A53** dan 1 jadwal dengan target **Samsung A54** (ubah chip Target HP di Studio/Batch).
  2. Verifikasi di `QueueScreen` filter `HP Ini` vs `Semua HP`, lalu cek staging masing-masing HP:
     ```powershell
     .\scripts\a53_a54_field_test_helper.ps1 -Action check-staging -Serial <SERIAL_A53>
     .\scripts\a53_a54_field_test_helper.ps1 -Action check-staging -Serial <SERIAL_A54>
     ```
- **Kriteria Lulus**:
  - A53 hanya mengunduh dan mengeksekusi item milik `target_device_id = A53`.
  - A54 hanya mengunduh dan mengeksekusi item milik `target_device_id = A54`.
  - Slot acak & kuota harian kedua HP sepenuhnya independen (`SELECT ... FOR UPDATE SKIP LOCKED` terisolasi).

### Skenario 9 — Simulasi Layar Verifikasi / Captcha → Instant Abort Tanpa Auto-Retry
- **Perangkat**: Samsung A53 atau A54
- **Langkah**:
  1. Saat autopilot aktif (atau uji dengan menampilkan layar Shopee berteks *"Verifikasi"*, *"Captcha"*, *"Geser"*, atau layar *"Login"* / *"Masuk"* — misalnya akun sedang logout di sesi uji khusus).
  2. Amati respons `ShoFastAccessibilityService`.
- **Kriteria Lulus**:
  - Otomasi **langsung berhenti seketika** (`instant abort`), Mini HUD & `WakeLock` dilepas bersih.
  - Notifikasi merah muncul memberi tahu pengguna untuk menyelesaikan verifikasi secara manual.
  - Status item berubah menjadi `failed` dengan **`retry_count` TIDAK bertambah** dan **TIDAK ada** jadwal Auto-Retry otomatis.

---

## 3. Audit Pasca-Uji Lapangan (Keamanan & Anti-Bot)

Setelah 9 skenario selesai, lakukan 4 pemeriksaan akhir:
1. **Audit PII `automation_logs`**: Periksa `GET /api/v1/logs` di kedua HP — pastikan tidak ada email, nomor telepon, saldo Rp, atau Bearer token mentah di `message` maupun `debug_node_dump`.
2. **Audit File Yatim (Orphan MP4)**:
   ```powershell
   .\scripts\a53_a54_field_test_helper.ps1 -Action check-staging -Serial <SERIAL_A53>
   .\scripts\a53_a54_field_test_helper.ps1 -Action check-staging -Serial <SERIAL_A54>
   ```
   Pastikan tidak ada MP4 tersisa di `Movies/ShoFast` atau staging untuk item yang sudah `completed`.
3. **Audit Distribusi Jadwal Acak**: Periksa timestamp `scheduled_at` beberapa item Batch di A53 & A54 — pastikan menit & detik acak, seluruhnya berada di dalam window WIB, dan selisih antar item pada HP yang sama selalu **≥ 45 menit**.
4. **Audit Build Release**: Ulangi minimal Skenario 1, 4, dan 8 memakai **Signed Release APK** (terhubung via `https://` atau `*.ts.net` / `*.local`, bukan IP mentah).

---

## 4. Tabel Sign-Off Uji Fisik (Micro-Step 8.1)

| # | Skenario | Perangkat | Tanggal (WIB) | Status (`PASS`/`FAIL`) | Catatan / ID Log |
|---|---|---|---|---|---|
| 1 | Locked Screen → Unlock Notif → `ACTION_USER_PRESENT` → Overlay 10d | A53 | _TBD_ | `PENDING` | |
| 2 | `[Tunda 5 Menit]` + Jitter | A53 | _TBD_ | `PENDING` | |
| 3 | `[Batal]` → Auto-Reschedule + MP4 Staging Utuh | A53 | _TBD_ | `PENDING` | |
| 4 | Upload 1 Produk *Posting Langsung Sekarang* | A53 | _TBD_ | `PENDING` | |
| 5 | Batch 6 Produk (1 OOS → Lanjut 5 + `warning`) | A53/A54 | _TBD_ | `PENDING` | |
| 6 | PC Mati 100% Offline → Room Exec → Auto-Sync PG | A53 | _TBD_ | `PENDING` | |
| 7 | Reboot HP → `BootCompletedReceiver` Restore Alarm | A53 | _TBD_ | `PENDING` | |
| 8 | Isolasi 2 HP (A53 Akun 1 vs A54 Akun 2) | A53 & A54 | _TBD_ | `PENDING` | |
| 9 | Deteksi Verifikasi / Captcha → Instant Abort (0 Retry) | A53/A54 | _TBD_ | `PENDING` | |

---

## 5. Prosedur Menandai `8.1` Selesai & Menerbitkan Rilis (`v1.0.0-rc.1` → `v1.0.0`)

1. Pastikan seluruh 9 baris pada tabel Sign-Off di atas berstatus **`PASS`**.
2. Konfigurasikan **4 GitHub Secrets Android Signing** (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) mengikuti panduan di [`CONTRIBUTING.md`](../CONTRIBUTING.md#3-rilis-keystore-android--github-secrets-semver).
3. Centang `[x]` pada Micro-Step `8.1` di [`Docs/09_IMPLEMENTATION_WORKFLOW.md`](09_IMPLEMENTATION_WORKFLOW.md), commit (`test(android): verify e2e physical device matrix on samsung a53 and a54`), dan push ke `main`.
4. Uji pipeline rilis terlebih dahulu dengan tag pre-release (otomatis `prerelease: true`, tanpa menimpa Docker `:latest`):
   ```bash
   git tag -a v1.0.0-rc.1 -m "chore(release): release candidate 1 after a53/a54 field testing"
   git push origin v1.0.0-rc.1
   ```
5. Unduh `shofast-v1.0.0-rc.1-release.apk` + `.sha256` dari GitHub Releases, verifikasi checksum, lalu lakukan smoke test singkat di A53 & A54.
6. Setelah 100% terverifikasi, terbitkan rilis stabil:
   ```bash
   git tag -a v1.0.0 -m "chore(release): ShoFast v1.0.0 production release"
   git push origin v1.0.0
   ```
