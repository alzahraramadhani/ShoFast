package com.shofast.app.domain.permissions

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import javax.inject.Inject
import javax.inject.Singleton

enum class ShoFastPermissionType(
    val title: String,
    val description: String,
) {
    ACCESSIBILITY(
        title = "Accessibility Service",
        description = "Wajib untuk otomatisasi unggah & sematkan keranjang produk di Shopee Video.",
    ),
    OVERLAY(
        title = "Tampil di Atas Aplikasi (Overlay)",
        description = "Menampilkan hitung mundur 10 detik & tombol [Batal] sebelum posting berjalan.",
    ),
    EXACT_ALARM(
        title = "Alarm & Pengingat Akurat",
        description = "Membangunkan perangkat tepat pada menit & detik jadwal acak anti-bot.",
    ),
    BATTERY_UNRESTRICTED(
        title = "Baterai Tidak Dibatasi (Unrestricted)",
        description = "Mencegah Samsung OneUI Deep Sleeping Apps membunuh jadwal saat HP standby.",
    ),
    NOTIFICATIONS(
        title = "Notifikasi Sistem",
        description = "Memberi tahu saat layar terkunci PIN atau terjadi error/Captcha Shopee.",
    ),
}

data class PermissionStatusItem(
    val type: ShoFastPermissionType,
    val isGranted: Boolean,
    val hint: String? = null,
)

data class PermissionHealthSnapshot(
    val accessibilityGranted: Boolean,
    val overlayGranted: Boolean,
    val exactAlarmGranted: Boolean,
    val batteryUnrestrictedGranted: Boolean,
    val notificationsGranted: Boolean,
    val sdkInt: Int,
    val manufacturer: String,
)

data class PermissionHealthReport(
    val items: List<PermissionStatusItem>,
    val grantedCount: Int,
    val totalCount: Int,
    val allGranted: Boolean,
    val isSamsungDevice: Boolean,
    val needsRestrictedSettingsGuide: Boolean,
    val missingTypes: List<ShoFastPermissionType>,
)

/**
 * Pure, unit-testable evaluator for the 5 required Android permissions + Samsung OneUI guidance.
 */
object DevicePermissionEvaluator {

    fun evaluate(snapshot: PermissionHealthSnapshot): PermissionHealthReport {
        val isSamsung = snapshot.manufacturer.equals("samsung", ignoreCase = true)
        val needsRestrictedGuide = snapshot.sdkInt >= 33 && !snapshot.accessibilityGranted

        val items = listOf(
            PermissionStatusItem(
                type = ShoFastPermissionType.ACCESSIBILITY,
                isGranted = snapshot.accessibilityGranted,
                hint = if (needsRestrictedGuide) {
                    "Android 13+: Buka Info Aplikasi → ⋮ → Izinkan pengaturan terbatas (Allow restricted settings) dulu."
                } else {
                    null
                },
            ),
            PermissionStatusItem(
                type = ShoFastPermissionType.OVERLAY,
                isGranted = snapshot.overlayGranted,
            ),
            PermissionStatusItem(
                type = ShoFastPermissionType.EXACT_ALARM,
                isGranted = snapshot.exactAlarmGranted,
            ),
            PermissionStatusItem(
                type = ShoFastPermissionType.BATTERY_UNRESTRICTED,
                isGranted = snapshot.batteryUnrestrictedGranted,
                hint = if (isSamsung && !snapshot.batteryUnrestrictedGranted) {
                    "OneUI: Pilih 'Tidak dibatasi' (Unrestricted) dan keluarkan ShoFast dari Deep Sleeping Apps."
                } else {
                    null
                },
            ),
            PermissionStatusItem(
                type = ShoFastPermissionType.NOTIFICATIONS,
                isGranted = snapshot.notificationsGranted,
            ),
        )

        val grantedCount = items.count { it.isGranted }
        val missing = items.filterNot { it.isGranted }.map { it.type }

        return PermissionHealthReport(
            items = items,
            grantedCount = grantedCount,
            totalCount = items.size,
            allGranted = missing.isEmpty(),
            isSamsungDevice = isSamsung,
            needsRestrictedSettingsGuide = needsRestrictedGuide,
            missingTypes = missing,
        )
    }
}

/**
 * Android runtime permission inspector and Settings deep-link Intent builder.
 */
@Singleton
open class DevicePermissionChecker @Inject constructor() {

    open fun inspect(context: Context): PermissionHealthReport {
        val snapshot = PermissionHealthSnapshot(
            accessibilityGranted = isAccessibilityServiceEnabled(context),
            overlayGranted = Settings.canDrawOverlays(context),
            exactAlarmGranted = isExactAlarmAllowed(context),
            batteryUnrestrictedGranted = isBatteryUnrestricted(context),
            notificationsGranted = areNotificationsAllowed(context),
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER.orEmpty(),
        )
        return DevicePermissionEvaluator.evaluate(snapshot)
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val masterEnabled = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        ) == 1
        if (!masterEnabled) return false

        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val pkg = context.packageName
        return enabledServices
            .split(':')
            .any { rawEntry ->
                val component = ComponentName.unflattenFromString(rawEntry.trim())
                component != null &&
                    component.packageName == pkg &&
                    component.className.endsWith(".ShoFastAccessibilityService")
            }
    }

    fun isExactAlarmAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun areNotificationsAllowed(context: Context): Boolean {
        val notifEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val runtimeGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            return notifEnabled && runtimeGranted
        }
        return notifEnabled
    }

    fun buildSettingsIntent(context: Context, type: ShoFastPermissionType): Intent {
        val pkgUri = Uri.fromParts("package", context.packageName, null)
        val intent = when (type) {
            ShoFastPermissionType.ACCESSIBILITY -> {
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            }

            ShoFastPermissionType.OVERLAY -> {
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            }

            ShoFastPermissionType.EXACT_ALARM -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                }
            }

            ShoFastPermissionType.BATTERY_UNRESTRICTED -> {
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            }

            ShoFastPermissionType.NOTIFICATIONS -> {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            }
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildAppInfoIntent(context: Context): Intent {
        val pkgUri = Uri.fromParts("package", context.packageName, null)
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
