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

## 3. Rilis & Versioning (Semantic Versioning)

Rilis resmi ditandai dengan Git Tag format `vMAJOR.MINOR.PATCH`:
```bash
git tag -a v0.1.0 -m "chore(release): initial MVP release"
git push origin v0.1.0
```
Push tag `v*.*.*` akan memicu workflow `.github/workflows/release.yml` secara otomatis untuk membangun image Docker backend ke GHCR, meng-compile APK Android, dan menerbitkan GitHub Release.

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
