<#
.SYNOPSIS
    ShoFast Samsung Galaxy A53 & A54 Physical Device Field-Test Helper (Micro-Step 8.1).

.DESCRIPTION
    Windows PowerShell 5.1 helper wrapping ADB diagnostics for Micro-Step 8.1 physical testing:
    - devices           : List attached Android devices with model and Android API level.
    - install           : Install Debug or Release APK onto a target device (-Serial, -ApkPath).
    - inspect           : Trigger DEBUG-only Live Shopee Node Inspector broadcast on target device.
    - check-permissions : Audit Accessibility, Overlay, Exact Alarm, Battery Unrestricted, Notifications.
    - check-alarms      : Inspect AlarmManager entries scheduled for com.shofast.app.
    - check-staging     : Inspect app-private staging MP4s and public Movies/ShoFast for orphan files.
    - logcat            : Stream filtered ShoFast / AndroidRuntime diagnostics.

.EXAMPLE
    .\scripts\a53_a54_field_test_helper.ps1 -Action devices
    .\scripts\a53_a54_field_test_helper.ps1 -Action check-permissions -Serial R5CT12345AB
    .\scripts\a53_a54_field_test_helper.ps1 -Action inspect -Serial R5CT12345AB
    .\scripts\a53_a54_field_test_helper.ps1 -Action install -Serial R5CT12345AB -Variant debug
#>

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("devices", "install", "inspect", "check-permissions", "check-alarms", "check-staging", "logcat")]
    [string]$Action,

    [Parameter(Mandatory = $false)]
    [string]$Serial = "",

    [Parameter(Mandatory = $false)]
    [ValidateSet("debug", "release")]
    [string]$Variant = "debug",

    [Parameter(Mandatory = $false)]
    [string]$ApkPath = "",

    [Parameter(Mandatory = $false)]
    [switch]$AllowDowngrade
)

$ErrorActionPreference = "Stop"
$PackageName = "com.shofast.app"
$InspectBroadcastAction = "com.shofast.app.debug.INSPECT_SHOPEE_NODES"

function Resolve-AdbPath {
    $fromPath = Get-Command adb -ErrorAction SilentlyContinue
    if ($fromPath) {
        return $fromPath.Source
    }
    $sdkCandidates = @()
    if ($env:LOCALAPPDATA) {
        $sdkCandidates += (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    }
    if ($env:ANDROID_HOME) {
        $sdkCandidates += (Join-Path $env:ANDROID_HOME "platform-tools\adb.exe")
    }
    if ($env:ANDROID_SDK_ROOT) {
        $sdkCandidates += (Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe")
    }
    foreach ($candidate in $sdkCandidates) {
        if ($candidate -and (Test-Path $candidate)) {
            return $candidate
        }
    }
    throw "adb.exe tidak ditemukan di PATH maupun Android SDK platform-tools. Pastikan Android SDK terpasang."
}

function Invoke-Adb {
    param(
        [string]$AdbExe,
        [string[]]$AdbArgs
    )
    if ($Serial) {
        $fullArgs = @("-s", $Serial) + $AdbArgs
    } else {
        $fullArgs = $AdbArgs
    }
    & $AdbExe @fullArgs
}

function Invoke-AdbCaptureMerged {
    param(
        [string]$AdbExe,
        [string[]]$AdbArgs
    )
    # In Windows PowerShell 5.1, merging stderr (2>&1) while $ErrorActionPreference = "Stop"
    # throws a terminating NativeCommandError whenever a remote shell command prints to stderr
    # (e.g., `ls` reporting a clean/non-existent Movies/ShoFast directory). Temporarily relax it.
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = Invoke-Adb -AdbExe $AdbExe -AdbArgs $AdbArgs 2>&1 | ForEach-Object { $_.ToString() }
        return [PSCustomObject]@{
            ExitCode = $LASTEXITCODE
            Lines    = @($output)
        }
    } finally {
        $ErrorActionPreference = $prevEap
    }
}

function Ensure-DeviceSelected {
    param([string]$AdbExe)
    $rawLines = & $AdbExe devices | Select-Object -Skip 1 | Where-Object { $_ -match "\tdevice$" }
    $connected = @($rawLines | ForEach-Object { ($_ -split "\t")[0].Trim() })
    if ($connected.Count -eq 0) {
        throw "Tidak ada perangkat Android yang terhubung via ADB (pastikan USB Debugging aktif di Samsung A53/A54)."
    }
    if (-not $Serial) {
        if ($connected.Count -gt 1) {
            throw "Terdeteksi $($connected.Count) perangkat ($($connected -join ', ')). Wajib tentukan parameter -Serial <DEVICE_SERIAL>."
        }
        $script:Serial = $connected[0]
        Write-Host "[INFO] Menggunakan perangkat tunggal terdeteksi: $script:Serial" -ForegroundColor Cyan
    } elseif ($connected -notcontains $Serial) {
        throw "Perangkat '$Serial' tidak ditemukan pada 'adb devices'. Perangkat aktif: $($connected -join ', ')"
    }
}

$AdbExe = Resolve-AdbPath
Write-Host "[INFO] ADB: $AdbExe" -ForegroundColor DarkGray

switch ($Action) {
    "devices" {
        Write-Host "=== Perangkat Android Terhubung ===" -ForegroundColor Cyan
        $lines = & $AdbExe devices -l | Select-Object -Skip 1 | Where-Object { $_.Trim().Length -gt 0 }
        if (-not $lines) {
            Write-Host "Tidak ada perangkat terhubung. Sambungkan Samsung A53/A54 via USB dan aktifkan USB Debugging." -ForegroundColor Yellow
            exit 0
        }
        foreach ($line in $lines) {
            Write-Host "  $line"
            if ($line -match "^(\S+)\s+device\b") {
                $devSerial = $Matches[1]
                $model = ("" + (& $AdbExe -s $devSerial shell getprop ro.product.model)).Trim()
                $release = ("" + (& $AdbExe -s $devSerial shell getprop ro.build.version.release)).Trim()
                $sdk = ("" + (& $AdbExe -s $devSerial shell getprop ro.build.version.sdk)).Trim()
                Write-Host "    -> Model: $model | Android $release (API $sdk)" -ForegroundColor Green
            }
        }
    }

    "install" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        $repoRoot = Split-Path -Parent $PSScriptRoot
        if (-not $ApkPath) {
            if ($Variant -eq "debug") {
                $ApkPath = Join-Path $repoRoot "android\app\build\outputs\apk\debug\app-debug.apk"
            } else {
                $ApkPath = Join-Path $repoRoot "android\app\build\outputs\apk\release\app-release.apk"
            }
        }
        if (-not (Test-Path $ApkPath)) {
            throw "File APK tidak ditemukan di: $ApkPath. Jalankan .\gradlew assemble$(($Variant.Substring(0,1).ToUpper()) + $Variant.Substring(1)) terlebih dahulu."
        }
        $installArgs = @("install", "-r")
        if ($AllowDowngrade) {
            $installArgs += "-d"
        }
        $installArgs += $ApkPath
        Write-Host "[INFO] Menginstal $ApkPath ke perangkat $Serial..." -ForegroundColor Cyan
        Invoke-Adb -AdbExe $AdbExe -AdbArgs $installArgs
        if ($LASTEXITCODE -ne 0) {
            throw "adb install gagal dengan exit code $LASTEXITCODE (jika mengganti dari CI Release ke Debug lokal, tambahkan -AllowDowngrade atau uninstall terlebih dahulu)."
        }
        Write-Host "[OK] Instalasi selesai. Ingat: untuk sideload Android 13+, buka App Info -> menu titik tiga -> Allow restricted settings." -ForegroundColor Green
    }

    "inspect" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        $pkgDump = Invoke-AdbCaptureMerged -AdbExe $AdbExe -AdbArgs @("shell", "dumpsys", "package", $PackageName)
        $isDebuggable = ($pkgDump.Lines | Select-String -Pattern "flags=\[.*DEBUGGABLE")
        if (-not $isDebuggable) {
            Write-Host "[WARN] $PackageName tidak berstatus DEBUGGABLE (kemungkinan Release APK terpasang). Live Node Inspector sengaja nonaktif di Release APK." -ForegroundColor Yellow
        }
        Write-Host "[INFO] Mengirim broadcast Live Shopee Node Inspector (khusus Debug APK) ke $Serial..." -ForegroundColor Cyan
        Write-Host "[INFO] Jika com.shopee.id sedang terbuka, dump ter-redaksi (<= 4 KB) langsung disimpan ke Room automation_logs." -ForegroundColor Gray
        Write-Host "[INFO] Jika belum terbuka, inspector otomatis armed untuk menangkap layar com.shopee.id berikutnya." -ForegroundColor Gray
        Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "am", "broadcast", "-p", $PackageName, "-a", $InspectBroadcastAction)
        if ($LASTEXITCODE -ne 0) {
            throw "am broadcast gagal dengan exit code $LASTEXITCODE"
        }
        Write-Host "[NEXT] Buka HomeScreen -> Semua Log di ShoFast (atau GET /api/v1/logs) untuk membaca langkah LIVE_NODE_INSPECTOR." -ForegroundColor Green
    }

    "check-permissions" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        Write-Host "=== Audit 5 Izin + Samsung OneUI ($Serial) ===" -ForegroundColor Cyan

        Write-Host "`n[1/5] Accessibility Service (enabled_accessibility_services):" -ForegroundColor Yellow
        $acc = Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "settings", "get", "secure", "enabled_accessibility_services")
        Write-Host "  $acc"

        Write-Host "`n[2/5] Overlay (SYSTEM_ALERT_WINDOW):" -ForegroundColor Yellow
        Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "appops", "get", $PackageName, "SYSTEM_ALERT_WINDOW")

        Write-Host "`n[3/5] Exact Alarm (SCHEDULE_EXACT_ALARM):" -ForegroundColor Yellow
        Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "appops", "get", $PackageName, "SCHEDULE_EXACT_ALARM")

        Write-Host "`n[4/5] Battery Unrestricted (deviceidle whitelist):" -ForegroundColor Yellow
        $wl = Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "dumpsys", "deviceidle", "whitelist") | Select-String -Pattern $PackageName
        if ($wl) {
            $wl | ForEach-Object { Write-Host "  $($_.Line)" -ForegroundColor Green }
        } else {
            Write-Host "  [WARN] $PackageName belum masuk deviceidle whitelist! Set Battery -> Unrestricted di Samsung OneUI." -ForegroundColor Red
        }

        Write-Host "`n[5/5] Notifications (POST_NOTIFICATIONS):" -ForegroundColor Yellow
        Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "dumpsys", "package", $PackageName) | Select-String -Pattern "POST_NOTIFICATIONS" | Select-Object -First 5 | ForEach-Object {
            Write-Host "  $($_.Line.Trim())"
        }
    }

    "check-alarms" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        Write-Host "=== ExactAlarm Terjadwal untuk $PackageName ($Serial) ===" -ForegroundColor Cyan
        $alarmMatches = Invoke-Adb -AdbExe $AdbExe -AdbArgs @("shell", "dumpsys", "alarm") | Select-String -Pattern $PackageName -Context 1, 2
        if ($alarmMatches) {
            $alarmMatches | ForEach-Object { Write-Host $_.ToString() }
        } else {
            Write-Host "Tidak ditemukan alarm aktif untuk $PackageName pada dumpsys alarm." -ForegroundColor Yellow
        }
    }

    "check-staging" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        Write-Host "=== Audit File Staging & Galeri Publik ($Serial) ===" -ForegroundColor Cyan

        $stagingPath = "/storage/emulated/0/Android/data/$PackageName/files/Movies/staging"
        Write-Host "`n[1] App-Private Staging ($stagingPath):" -ForegroundColor Yellow
        $stagingRes = Invoke-AdbCaptureMerged -AdbExe $AdbExe -AdbArgs @("shell", "ls", "-lh", $stagingPath)
        if ($stagingRes.ExitCode -eq 0 -and $stagingRes.Lines.Count -gt 0) {
            $stagingRes.Lines | ForEach-Object { Write-Host "  $_" }
        } elseif (($stagingRes.Lines -join " ") -match "Permission denied") {
            Write-Host "  [INFO] Akses langsung Android/data dibatasi OneUI; mencoba fallback run-as (khusus Debug APK)..." -ForegroundColor DarkYellow
            $runAsRes = Invoke-AdbCaptureMerged -AdbExe $AdbExe -AdbArgs @("shell", "run-as", $PackageName, "ls", "-lh", $stagingPath)
            $runAsRes.Lines | ForEach-Object { Write-Host "  $_" }
        } else {
            Write-Host "  (Kosong / direktori staging belum dibuat)" -ForegroundColor Green
        }

        $publicPath = "/storage/emulated/0/Movies/ShoFast"
        Write-Host "`n[2] Public MediaStore Gallery ($publicPath — wajib kosong setelah completed):" -ForegroundColor Yellow
        $publicRes = Invoke-AdbCaptureMerged -AdbExe $AdbExe -AdbArgs @("shell", "ls", "-lh", $publicPath)
        if ($publicRes.ExitCode -eq 0 -and $publicRes.Lines.Count -gt 0) {
            $publicRes.Lines | ForEach-Object { Write-Host "  $_" }
        } else {
            Write-Host "  (Bersih — tidak ada file MP4 yatim di Movies/ShoFast)" -ForegroundColor Green
        }
    }

    "logcat" {
        Ensure-DeviceSelected -AdbExe $AdbExe
        Write-Host "=== Streaming Logcat ShoFast ($Serial) — Tekan Ctrl+C untuk berhenti ===" -ForegroundColor Cyan
        Invoke-Adb -AdbExe $AdbExe -AdbArgs @("logcat", "-v", "time", "ShoFast*:V", "AndroidRuntime:E", "*:S")
    }
}
