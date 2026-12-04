# 05 — Spesifikasi Android Accessibility Engine & Autopilot (Kotlin)

Dokumen ini merupakan panduan teknis mendalam untuk membangun otak otomatisasi pada aplikasi Android **ShoFast** (ditargetkan pada **Samsung Galaxy A53 & A54** OneUI Android 13–15, aplikasi `com.shopee.id` **Bahasa Indonesia**) menggunakan **Kotlin**, **AccessibilityService**, **App-Private Staging + JIT MediaStore**, **AlarmManager**, **PowerManager.WakeLock**, **Keyguard Flow**, dan **Floating Overlay**.

---

## 1. Dependensi & Arsitektur Android

- **Bahasa**: Kotlin (`2.0+`), Coroutines & Flow
- **UI**: Jetpack Compose (Material 3) + Media3 ExoPlayer (preview modal) + Coil (thumbnail tercache)
- **Dependency Injection**: Hilt (`dagger.hilt.android`)
- **Offline Storage & Sync**: **Room (SQLite Offline Cache)** + **Ktor Client (REST + SSE)** agar HP tetap mengeksekusi jadwal 3–5 hari meski PC lokal mati
- **Keamanan Kredensial & Jaringan**: **Android Keystore / Tink Encrypted DataStore** + `network_security_config.xml` (cleartext terbatas LAN/Tailscale saat fase PC lokal; HTTPS wajib untuk VPS) + `android:allowBackup="false"`
- **Background & Schedule**: `WorkManager` (Eager Pre-Download ke staging) + `AlarmManager` (`setExactAndAllowWhileIdle` untuk eksekusi tepat di detik jadwal acak)
- **Target SDK**: `minSdk = 26` (Android 8.0), `targetSdk = 34` (Android 14)

---

## 2. Izin Wajib (`AndroidManifest.xml`), Receivers & Samsung OneUI Guardrails

```xml
<application
    android:allowBackup="false"
    android:networkSecurityConfig="@xml/network_security_config" ...>
```

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<!-- Akses penyimpanan media di Android 13+ dan Android <= 12 -->
<uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="29" />
```

### Wajib Android 14 ForegroundService & Receivers
1. **`AutopilotForegroundService`**: Wajib mendeklarasikan `android:foregroundServiceType="specialUse"` beserta tag `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Scheduled Shopee Video upload automation" />`.
2. **Pemulihan Alarm Sistem**: Daftarkan receiver untuk `BOOT_COMPLETED`, `ACTION_MY_PACKAGE_REPLACED`, dan `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` agar seluruh `ExactAlarm` dari Room DB otomatis didaftarkan ulang setelah HP restart atau update APK.
3. **Panduan 5-Permission + Samsung OneUI Health Checker**:
   - Memeriksa 5 izin: **Accessibility**, **Overlay (`SYSTEM_ALERT_WINDOW`)**, **Exact Alarm**, **Ignore Battery Optimization** (keluar dari *Sleeping/Deep Sleeping Apps* OneUI), dan **`POST_NOTIFICATIONS`** (Android 13+).
   - Pada sideload APK di Samsung A53/A54 Android 13–15, tombol Accessibility menyertakan panduan **Allow Restricted Settings** (`App Info → ⋮ → Allow restricted settings`).

### Konfigurasi `res/xml/accessibility_service_config.xml`
Hanya dengarkan event dari aplikasi Shopee (`com.shopee.id`) saat mode autopilot aktif agar hemat baterai dan tidak membebani sistem.

```xml
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged|typeViewScrolled"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagDefault|flagRetrieveInteractiveWindows|flagReportViewIds|flagIncludeNotImportantViews"
    android:canPerformGestures="true"
    android:canRetrieveWindowContent="true"
    android:description="@string/accessibility_service_desc"
    android:notificationTimeout="150"
    android:packageNames="com.shopee.id" />
```

---

## 3. App-Private Staging & Just-in-Time MediaStore Publish

Aplikasi Shopee Video mengurutkan galeri berdasarkan **`DATE_ADDED` / `DATE_MODIFIED` terbaru**. Memasukkan file berhari-hari sebelumnya ke `Movies/ShoFast/` akan mengotori galeri HP dan gagal menjamin posisi #1 karena `DATE_ADDED` dikunci sistem pada Android 11+. Oleh karena itu digunakan pola **Staging + Just-in-Time (JIT) Publish**:

1. **Eager Pre-Download ke App-Private Staging (`WorkManager`)**: Segera setelah item dibuat untuk HP target (`target_device_id`), `VideoPreDownloadWorker` mengunduh MP4 ke sandbox privat `getExternalFilesDir(Environment.DIRECTORY_MOVIES)/staging/sf_{queueId}.mp4`, memverifikasi hash SHA-256, menyimpan path di Room, lalu mengirim `DELETE /api/v1/videos/cache/{task_id}` ke FastAPI.
2. **Just-in-Time MediaStore Publish (T-3 Detik Sebelum Buka Shopee)**:
   ```kotlin
   // Insert ke MediaStore dengan IS_PENDING = 1 -> salin stream -> set IS_PENDING = 0
   // sehingga DATE_ADDED & DATE_MODIFIED ter-stamp detik itu juga (pasti urutan #1 di Galeri)
   ```
   Setelah copy selesai dan `IS_PENDING = 0`, panggil `MediaScannerConnection.scanFile(...)` dan tunggu 2–3 detik sebelum membuka `com.shopee.id`.
3. **Auto-Cleanup Pasca Sukses vs `[Batal]`**:
   - Setelah upload berhasil (`completed`), hapus entri publik via `contentResolver.delete(mediaUri, null, null)` **dan** hapus file di *app-private staging*.
   - Jika pengguna menekan **`[Batal]`** pada Overlay Countdown (yang memicu Auto-Reschedule), file MP4 di *app-private staging* **TIDAK dihapus** (hanya entri MediaStore JIT bila sempat dibuat yang dibersihkan).

---

## 4. Mode Eksekusi Hybrid (WakeActivity + Daily Phone Keyguard Flow + Overlay 10 Detik)

Saat `AlarmManager` memicu waktu posting (atau pengguna menekan tombol `Jalankan Manual` di Home Page):
1. `AutopilotForegroundService` aktif dengan notifikasi persisten.
2. Gunakan `PowerManager.PARTIAL_WAKE_LOCK` (menghindari `SCREEN_BRIGHT_WAKE_LOCK` yang deprecated) bersama translucent **`WakeActivity`** dengan `setShowWhenLocked(true)` dan `setTurnScreenOn(true)` untuk menyalakan layar secara bersih di Android 8–15.
3. **Daily Phone Keyguard Flow (`KeyguardManager.isKeyguardLocked`)**:
   - Karena Samsung A53 & A54 adalah HP harian ber-PIN/Sidik Jari (dan Android melarang bypass lock screen), jika layar dalam keadaan terkunci, sistem mengirim notifikasi Heads-Up/Full-Screen prioritas tinggi: *"Waktunya Posting Video #N — Buka kunci layar untuk memulai"*.
   - `UserPresentReceiver` mendengarkan `Intent.ACTION_USER_PRESENT` dengan *grace window* **10 menit**. Begitu layar dibuka, sistem langsung melanjutkan ke Overlay Countdown 10 detik. Jika lewat 10 menit tidak dibuka, catat `SCREEN_LOCKED_TIMEOUT` dan picu Auto-Retry.
4. Tampilkan **Floating Overlay Countdown (10 Detik)** menggunakan `WindowManager`:
   - Teks: `"Autopilot ShoFast akan memposting: Raket Nyamuk... dalam 9 dtk"`
   - Tombol:
     - **`[Tunda 5 Menit]`**: Geser jadwal `+5 menit` (+ jitter acak 15–45 detik).
     - **`[Batal]`**: **Auto-Reschedule** item ke slot acak valid berikutnya (memakai `LocalRandomRescheduler` jika PC mati, lalu sinkron ke FastAPI saat online), **mempertahankan MP4 di staging**.
     - **`[Jalan Sekarang]`**: Langsung masuk ke JIT MediaStore Publish + eksekusi Shopee.
5. Setelah 10 detik (atau user klik *Jalan Sekarang*), overlay mengecil menjadi **Mini Floating HUD** di sudut layar yang menampilkan progress langkah (`1/7` s/d `7/7`) serta tombol darurat merah **`[STOP]`** (langsung menghentikan coroutine state machine dan melepas WakeLock).

---

## 5. State Machine `ShoFastAccessibilityService` (`com.shopee.id` — Bahasa Indonesia)

### Live Shopee Node Inspector Mode (Wajib Sebelum Hardcoding Selector)
Sebelum mengunci selector `STATE_1`–`STATE_7`, `ShoFastAccessibilityService` menyediakan **Live Node Inspector Mode** (*dry-run dumper* yang otomatis meredaksi PII) untuk memotret hierarki node nyata aplikasi `com.shopee.id` Bahasa Indonesia langsung pada Samsung A53 & A54.

Mesin pencari node menggunakan **Strategi Pencarian Bertingkat (Multi-Strategy Node Finder)**:
1. Prioritas 1: Cari berdasarkan **Text / Content-Description** Bahasa Indonesia (dan fallback EN), contoh: `["Posting", "Unggah", "Upload", "Post"]` (case-insensitive).
2. Prioritas 2: Cari berdasarkan **ClassName + Posisi / Hierarchy** (misal `EditText` pertama di halaman posting untuk Caption).
3. Prioritas 3: Jika node tidak mendukung `ACTION_CLICK` langsung, gunakan **`dispatchGesture()`** di titik tengah `Rect` node tersebut dengan **variasi acak `±12px`**.

### Diagram Alur State Machine

```mermaid
stateDiagram-v2
    [*] --> STATE_1_LAUNCH_SHOPEE
    STATE_1_LAUNCH_SHOPEE --> STATE_2_PICK_GALLERY_VIDEO : Klik Tab Video -> Klik (+) / Upload
    STATE_2_PICK_GALLERY_VIDEO --> STATE_3_VIDEO_EDITOR : Pilih Galeri -> Klik Video #1 -> Lanjutkan
    STATE_3_VIDEO_EDITOR --> STATE_4_INPUT_CAPTION : Suara Asli Biarkan Default -> Lanjutkan
    STATE_4_INPUT_CAPTION --> STATE_5_ATTACH_PRODUCTS : Input Caption & Hashtag (ACTION_SET_TEXT)
    STATE_5_ATTACH_PRODUCTS --> STATE_6_SAFETY_CHECK : Loop 1..6 Produk (>=1 berhasil lanjut, 0 abort)
    STATE_6_SAFETY_CHECK --> STATE_7_POST_AND_VERIFY : Pastikan Share Sosmed OFF -> Klik Posting
    STATE_7_POST_AND_VERIFY --> [*] : Sync Room+API -> Hapus MediaStore & Staging -> Tutup Shopee
```

### Detail Setiap State & Penanganannya

| State | Nama Langkah | Aksi Otomatis di Aplikasi Shopee (`com.shopee.id`) | Watchdog Timeout |
|---|---|---|---|
| **STATE 1** | `LAUNCH_SHOPEE` | Luncurkan `com.shopee.id` (`FLAG_ACTIVITY_NEW_TASK \| FLAG_ACTIVITY_CLEAR_TOP`). Jika muncul pop-up promo/iklan awal, cari tombol tutup (`X`, `Tutup`, `Nanti`) dan klik. Ketuk tab **`Video`** / **`Live & Video`** di navigasi bawah, lalu ketuk ikon **`+`** (buat video). | 25 dtk |
| **STATE 2** | `PICK_GALLERY_VIDEO` | Panggil JIT MediaStore Publish (bila belum), lalu di layar kamera Shopee Video ketuk **`Galeri`** / **`Unggah`** -> tab **`Video`** -> ketuk item grid paling kiri-atas (index 0) -> ketuk **`Lanjutkan`** / **`Berikutnya`**. | 25 dtk |
| **STATE 3** | `VIDEO_EDITOR` | Pertahankan **Suara Asli** video utuh (tidak mengganti musik) -> langsung ketuk **`Lanjutkan`** / **`Berikutnya`** menuju halaman Detail Postingan. | 20 dtk |
| **STATE 4** | `INPUT_CAPTION` | Fokuskan `EditText` deskripsi/caption, set teks **utamanya via `ACTION_SET_TEXT`** (hindari clipboard agar tidak memicu popup paste Android 13+; fallback clipboard hanya jika `ACTION_SET_TEXT` ditolak node) berisi `caption_text + " " + hashtags.joinToString(" ")`. Tutup keyboard (`GLOBAL_ACTION_BACK` bila menutupi tombol bawah). | 20 dtk |
| **STATE 5** | `ATTACH_PRODUCTS` | Ketuk **`Tambah Produk`** / **`Tambah Keranjang`**. Loop 1–6 produk:<br>1. Cari menggunakan `resolved_url` (atau fallback 4–5 kata pertama `product_name`).<br>2. Tunggu hasil (2.5–3.5 dtk) -> klik **`Tambah`** / checkbox hasil terbaik.<br>3. **Kebijakan Kegagalan Parsial**: Jika sebagian produk stok habis/non-affiliate, catat `warning` di `automation_logs` dan lanjutkan. **Jika ≥ 1 produk berhasil**, ketuk **`Selesai`**/`Simpan`; **jika 0 produk berhasil**, batalkan upload agar tidak posting video tanpa keranjang! | 30 dtk / produk |
| **STATE 6** | `PRE_POST_SAFETY_CHECK` | Pindai toggle berbagi otomatis (`WhatsApp`, `Instagram`, `Facebook`, dll.). Pastikan toggle berbagi media sosial eksternal berada pada **`isChecked == false`**. Jika menyala, klik untuk mematikan. | 10 dtk |
| **STATE 7** | `POST_AND_VERIFY` | Ketuk **`Posting`** / **`Unggah`**. Tunggu konfirmasi unggah sukses (maks 45–60 detik). Setelah terkonfirmasi: update Room DB -> `completed` (sinkron ke FastAPI saat online), simpan log sukses, hapus file di `MediaStore` & *app-private staging*, dan tutup/kembalikan fokus. | 60 dtk |

---

## 6. Mesin Humanisasi Anti-Bot (`Humanizer.kt`)

```kotlin
object Humanizer {
    private val random = java.security.SecureRandom()

    /** Jeda acak natural antar klik atau transisi halaman (1.8 - 4.2 detik) */
    suspend fun humanDelay(minMs: Long = 1800L, maxMs: Long = 4200L) {
        val delayMs = minMs + (random.nextDouble() * (maxMs - minMs)).toLong()
        kotlinx.coroutines.delay(delayMs)
    }

    /** Ketuk node menggunakan gesture sentuhan nyata dengan jitter koordinat +-12px */
    fun tapNodeWithJitter(
        service: AccessibilityService,
        node: AccessibilityNodeInfo,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)

        val jitterX = random.nextInt(25) - 12 // -12 .. +12 px
        val jitterY = random.nextInt(25) - 12
        val targetX = (rect.centerX() + jitterX).coerceIn(rect.left + 2, rect.right - 2).toFloat()
        val targetY = (rect.centerY() + jitterY).coerceIn(rect.top + 2, rect.bottom - 2).toFloat()

        val path = android.graphics.Path().apply { moveTo(targetX, targetY) }
        val gestureDuration = 65L + random.nextInt(55) // 65 - 120 ms durasi sentuh jari manusia
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, gestureDuration))
            .build()

        service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                onComplete?.invoke(true)
            }
            override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                onComplete?.invoke(false)
            }
        }, null)
    }
}
```

---

## 7. Penanganan Error, Redaksi PII & Auto-Retry

1. **Redaksi PII pada `debug_node_dump`**: Sebelum menyimpan ringkasan node tree ke `automation_logs`, seluruh teks yang menyerupai saldo/rupiah (`Rp...`), nomor telepon, email, atau deretan digit panjang (`>= 6 digit`) **wajib disamarkan (`[REDACTED]`)** dan ukuran dump dibatasi maksimal **4 KB**.
2. **Deteksi Captcha / Login Instant Abort**: Jika ditemukan kata kunci `"Verifikasi"`, `"Captcha"`, `"Puzzle"`, `"Geser"`, `"Login"`, atau `"Masuk"` pada node layar:
   - `ShoFastAccessibilityService` **berhenti seketika** tanpa menyentuh apapun lagi.
   - **Jangan** memicu auto-retry; tandai item `failed` dan kirim notifikasi merah prioritas tinggi ke pengguna untuk dicek manual.
3. **Auto-Retry Transien**: Jika gagal akibat timeout > 25 detik, gangguan jaringan, atau popup iklan tak dikenal dan `retry_count < auto_retry_max (2)`, jadwalkan ulang via `AlarmManager` **5 menit + jitter acak (20–90 detik)** ke depan. Jika mencapai batas, tandai `failed` di tab `Gagal`.
4. **Pemulihan Crash Proses**: Saat `BootCompletedReceiver` atau app startup mendeteksi item terjebak di `processing` lebih dari 5 menit tanpa service aktif, kembalikan ke `ready` (atau jadwalkan retry bila kuota retry masih ada) agar tidak ada antrean menggantung.
