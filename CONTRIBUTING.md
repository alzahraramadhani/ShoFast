# Panduan Kontribusi & Version Control ShoFast

Terima kasih telah berkontribusi pada pengembangan **ShoFast**! Dokumen ini menjelaskan standar alur kerja Git, format commit industri (**Conventional Commits**), rilis SemVer, setup toolchain lokal, dan kepatuhan anti-bot yang wajib dipatuhi.

---

## 1. Strategi Branching (GitHub Flow)

Repositori ini menggunakan **GitHub Flow**:
- **`main`**: Branch utama yang selalu stabil, bersih, dan siap dijalankan/dirilis.
- **Branch Fitur / Perbaikan (untuk kolaborasi manual atau Pull Request)**:
  - `feat/<nama-fitur>` — Fitur baru (misal: `feat/ffmpeg-anti-duplicate`, `feat/accessibility-cart-tagger`)
  - `fix/<nama-bug>` — Perbaikan bug (misal: `fix/shopee-gallery-picker`)
  - `docs/<topik>` — Pembaruan dokumentasi (misal: `docs/api-spec-update`)
  - `ci/<topik>` — Konfigurasi CI/CD & otomasi repo (misal: `ci/android-gradle-cache`)
  - `refactor/<topik>` — Refactoring kode tanpa mengubah perilaku fitur
  - `style/<topik>` — Perbaikan UI/Compose layout atau formatting kode

> **Catatan**: Untuk AI coding agent pada proyek ini, aturan *auto-commit & direct push* ke `main` diatur khusus di [`AGENTS.md`](AGENTS.md). Untuk kolaborasi paralel oleh developer manusia (**Al Zahra Ramadhani** & **Dalvin Widya Purnama**), gunakan branch fitur + Pull Request jika mengerjakan modul yang bersinggungan.

---

## 2. Standar Pesan Commit (Conventional Commits v1.0.0)

Setiap commit **wajib** mengikuti format berikut (divalidasi otomatis oleh `.github/workflows/repo-guard.yml`):

```text
<type>(<scope>): <subject>

[optional body]

[optional footer(s)]
```

### Daftar `<type>` yang Valid:
- `feat` : Penambahan fitur atau fungsionalitas baru
- `fix` : Perbaikan bug
- `docs` : Perubahan dokumentasi (`README.md`, `AGENTS.md`, `Docs/*`)
- `style` : Perubahan visual UI/Compose atau formatting kode tanpa ubah logika
- `refactor` : Restrukturisasi kode internal tanpa tambah fitur/ubah bug
- `perf` : Peningkatan performa (misal optimasi FFmpeg atau Coroutines)
- `test` : Penambahan atau pembaruan unit/integration test
- `build` : Perubahan sistem build, dependensi (`requirements.txt`, `build.gradle.kts`, `Dockerfile`)
- `ci` : Perubahan konfigurasi CI/CD GitHub Actions (`.github/workflows/*`)
- `chore` : Tugas pemeliharaan repo (`.gitignore`, lisensi, cleanup)
- `revert` : Mengembalikan commit sebelumnya

### Daftar `<scope>` yang Direkomendasikan:
- `backend`, `ffmpeg`, `scheduler`, `ai`, `shopee`, `tiktok`
- `android`, `accessibility`, `ui`, `overlay`, `mediastore`
- `postgres`, `db`, `room`, `security`, `ops`, `ci`, `repo`, `spec`, `readme`

### Contoh Commit yang Benar:
```bash
git commit -m "feat(scheduler): implement stratified random windowing algorithm"
git commit -m "feat(accessibility): add multi-product search loop up to 6 items"
git commit -m "fix(ffmpeg): strip tiktok encoder metadata tags properly"
git commit -m "docs(readme): update docker deployment instructions"
```

---

## 3. Rilis, Keystore Android & GitHub Secrets (SemVer)

Rilis resmi ditandai dengan Git Tag format `vMAJOR.MINOR.PATCH` (stabil) atau `vMAJOR.MINOR.PATCH-rc.N` (pre-release):
```bash
# Contoh Pre-Release (prerelease: true di GitHub Releases, melewati tag Docker :latest & major.minor)
git tag -a v1.0.0-rc.1 -m "chore(release): release candidate 1"
git push origin v1.0.0-rc.1

# Contoh Rilis Stabil (setelah 9 skenario uji fisik A53/A54 di Docs/10 lulus 100%)
git tag -a v1.0.0 -m "chore(release): ShoFast v1.0.0 production release"
git push origin v1.0.0
```
Push tag `v*.*.*` akan memicu workflow `.github/workflows/release.yml` yang menjalankan gate `verify-backend` (`ruff` + `alembic` + `pytest`) dan `verify-android` (`lintDebug` + `testDebugUnitTest`), mem-push image Docker backend ke GHCR, membangun **signed Release APK** (R8/ProGuard aktif + `apksigner verify` + `.sha256`), dan menerbitkan GitHub Release.

> **Strict S7 Signing Policy**: `release.yml` **wajib gagal keras** (*fail hard*) apabila salah satu dari 4 GitHub Secrets di bawah belum dikonfigurasi — pipeline tidak pernah fallback ke Debug atau Unsigned APK.

### 3.1. Membuat Android Release Keystore (`keytool`)
Jalankan di luar folder repositori (mis. `C:\Keys\` atau `~/keys/`) agar file `.jks` **tidak pernah** menyentuh folder Git:
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v `
  -keystore "$HOME\shofast-release.jks" `
  -storetype PKCS12 `
  -keyalg RSA -keysize 2048 -validity 10000 `
  -alias shofast-release
```

### 3.2. Encode Base64 & Konfigurasi 4 GitHub Secrets
Encode file `.jks` ke Base64 satu baris:
```powershell
# Windows PowerShell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\shofast-release.jks")) | Set-Clipboard
```
```bash
# Linux / macOS
base64 -w 0 ~/shofast-release.jks
```
Tambahkan 4 *Repository Secrets* di **GitHub → Settings → Secrets and variables → Actions**:
1. `ANDROID_KEYSTORE_BASE64` — Output Base64 dari `shofast-release.jks`
2. `ANDROID_KEYSTORE_PASSWORD` — Password keystore
3. `ANDROID_KEY_ALIAS` — Alias key (mis. `shofast-release`)
4. `ANDROID_KEY_PASSWORD` — Password key (pada PKCS12 umumnya sama dengan keystore password)

### 3.3. Build Signed Release APK Secara Lokal (Opsional)
Untuk build signed lokal, buat file `android/keystore.properties` (sudah masuk `.gitignore` dan diblokir `repo-guard.yml`):
```properties
storeFile=C:/Users/<USER>/shofast-release.jks
storePassword=<PASSWORD_KEYSTORE>
keyAlias=shofast-release
keyPassword=<PASSWORD_KEY>
```
Lalu jalankan `.\gradlew assembleRelease` di folder `android/` (env var CI selalu diprioritaskan di atas `keystore.properties`).

---

## 4. Aturan Ketat Sebelum Commit & PR
1. **DILARANG** menyertakan `.env`, API Key (Gemini), `DATABASE_URL` kredensial produksi, Device Token, keystore (`.jks`), file `.mp4` uji coba, atau `.csv` laporan komisi pribadi. `.github/workflows/repo-guard.yml` memindai baik nama file maupun isi kontennya.
2. **Wajib Mematuhi Aturan Anti-Bot**: Tidak boleh ada kode scraping private API Shopee atau scraping halaman komisi via Accessibility Service (lihat [`AGENTS.md`](AGENTS.md) Bagian 3).
3. Pastikan test lokal (`pytest` untuk `backend/` atau `./gradlew testDebugUnitTest` untuk `android/`) lolos sebelum melakukan push.

---

## 5. Setup Lingkungan Pengembangan Lokal (Windows)

1. **Android JDK 17 (Wajib Sama dengan CI Temurin 17)**:
   - Gunakan JBR 17 bawaan Android Studio (`C:\Program Files\Android\Android Studio\jbr`) agar Gradle tidak memakai JDK global lain (mis. JDK 22):
     ```powershell
     $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
     $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
     ```
   - Platform SDK terverifikasi: `android-33` dan `android-34`.
2. **Docker Desktop**:
   - Pastikan **Docker Desktop daemon** menyala sebelum menjalankan `docker compose up --build` atau database pengujian `postgres:16-alpine`.
3. **Git Hooks Lokal**:
   - Repositori ini menggunakan hook `.git/hooks/pre-commit`, `.git/hooks/commit-msg`, dan `.git/hooks/post-commit` (otomatis menjalankan `git push origin main` setelah commit; gunakan `SHOFAST_NO_AUTOPUSH=1` hanya bila eksplisit mengerjakan branch lokal sementara).
