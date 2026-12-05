package com.shofast.app.domain.permissions

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DevicePermissionHealthTest {

    @Test
    fun evaluatesAllFivePermissionsGrantedCleanly() {
        val report = DevicePermissionEvaluator.evaluate(
            PermissionHealthSnapshot(
                accessibilityGranted = true,
                overlayGranted = true,
                exactAlarmGranted = true,
                batteryUnrestrictedGranted = true,
                notificationsGranted = true,
                sdkInt = 34,
                manufacturer = "samsung",
            ),
        )

        assertTrue(report.allGranted)
        assertEquals(5, report.grantedCount)
        assertEquals(5, report.totalCount)
        assertTrue(report.missingTypes.isEmpty())
        assertTrue(report.isSamsungDevice)
        assertFalse(report.needsRestrictedSettingsGuide)
        assertTrue(report.items.all { it.hint == null })
    }

    @Test
    fun enablesRestrictedSettingsAndOneUiBatteryHintsOnSamsungAndroid14() {
        val report = DevicePermissionEvaluator.evaluate(
            PermissionHealthSnapshot(
                accessibilityGranted = false,
                overlayGranted = true,
                exactAlarmGranted = true,
                batteryUnrestrictedGranted = false,
                notificationsGranted = true,
                sdkInt = 34,
                manufacturer = "Samsung",
            ),
        )

        assertFalse(report.allGranted)
        assertEquals(3, report.grantedCount)
        assertEquals(
            listOf(
                ShoFastPermissionType.ACCESSIBILITY,
                ShoFastPermissionType.BATTERY_UNRESTRICTED,
            ),
            report.missingTypes,
        )
        assertTrue(report.isSamsungDevice)
        assertTrue(report.needsRestrictedSettingsGuide)

        val accItem = report.items.first { it.type == ShoFastPermissionType.ACCESSIBILITY }
        assertNotNull(accItem.hint)
        assertTrue(accItem.hint!!.contains("Allow restricted settings", ignoreCase = true))

        val batteryItem = report.items.first { it.type == ShoFastPermissionType.BATTERY_UNRESTRICTED }
        assertNotNull(batteryItem.hint)
        assertTrue(batteryItem.hint!!.contains("Deep Sleeping Apps", ignoreCase = true))
    }

    @Test
    fun doesNotShowRestrictedSettingsGuideBelowAndroid13() {
        val report = DevicePermissionEvaluator.evaluate(
            PermissionHealthSnapshot(
                accessibilityGranted = false,
                overlayGranted = false,
                exactAlarmGranted = false,
                batteryUnrestrictedGranted = false,
                notificationsGranted = false,
                sdkInt = 31,
                manufacturer = "Google",
            ),
        )

        assertFalse(report.allGranted)
        assertEquals(0, report.grantedCount)
        assertFalse(report.isSamsungDevice)
        assertFalse(report.needsRestrictedSettingsGuide)
        val batteryItem = report.items.first { it.type == ShoFastPermissionType.BATTERY_UNRESTRICTED }
        assertNull(batteryItem.hint)
    }

    @Test
    fun buildsValidAndroidSettingsDeepLinkIntentsForAllFivePermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val checker = DevicePermissionChecker()

        assertEquals(
            Settings.ACTION_ACCESSIBILITY_SETTINGS,
            checker.buildSettingsIntent(context, ShoFastPermissionType.ACCESSIBILITY).action,
        )
        assertEquals(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            checker.buildSettingsIntent(context, ShoFastPermissionType.OVERLAY).action,
        )
        assertEquals(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            checker.buildSettingsIntent(context, ShoFastPermissionType.EXACT_ALARM).action,
        )
        assertEquals(
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            checker.buildSettingsIntent(context, ShoFastPermissionType.BATTERY_UNRESTRICTED).action,
        )
        assertEquals(
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            checker.buildSettingsIntent(context, ShoFastPermissionType.NOTIFICATIONS).action,
        )
        assertEquals(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            checker.buildAppInfoIntent(context).action,
        )
    }

    @Test
    fun detectsAccessibilityServiceAcrossFullShortenedAndDisabledMasterSwitch() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val checker = DevicePermissionChecker()
        val pkg = context.packageName

        // Master switch OFF -> must return false even if service string exists
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "$pkg/$pkg.accessibility.ShoFastAccessibilityService",
        )
        assertFalse(checker.isAccessibilityServiceEnabled(context))

        // Master switch ON + full class name -> true
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertTrue(checker.isAccessibilityServiceEnabled(context))

        // Samsung OneUI shortened component name -> true
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.other.app/.OtherService:$pkg/.accessibility.ShoFastAccessibilityService",
        )
        assertTrue(checker.isAccessibilityServiceEnabled(context))

        // Spoofed/different class name containing substring -> false
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "$pkg/$pkg.accessibility.ShoFastAccessibilityServiceFake",
        )
        assertFalse(checker.isAccessibilityServiceEnabled(context))
    }
}
