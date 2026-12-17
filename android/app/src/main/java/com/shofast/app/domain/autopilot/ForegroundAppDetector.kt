package com.shofast.app.domain.autopilot

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class UsageEventRecord(
    val packageName: String,
    val className: String?,
    val eventType: Int,
    val timeStamp: Long,
)

interface ForegroundAppDetector {
    fun hasUsageStatsPermission(): Boolean
    fun isScreenInteractive(): Boolean
    fun detectForegroundPackage(): String?
    fun resolveAppLabel(packageName: String): String
}

/**
 * Pure, unit-testable resolver that derives the currently active foreground package from
 * chronological [UsageEventRecord] entries without polling Accessibility windows.
 */
internal fun resolveForegroundPackageFromEvents(events: List<UsageEventRecord>): String? {
    if (events.isEmpty()) return null

    val sorted = events.sortedBy { it.timeStamp }
    val activeComponents = LinkedHashMap<String, Pair<String, Long>>()
    var lastResumedPackage: String? = null

    for (event in sorted) {
        val pkg = event.packageName.trim()
        if (pkg.isEmpty()) continue
        val cls = event.className?.trim().orEmpty()
        val key = "$pkg/$cls"

        when (event.eventType) {
            EVENT_ACTIVITY_RESUMED -> {
                activeComponents[key] = pkg to event.timeStamp
                lastResumedPackage = pkg
            }

            EVENT_ACTIVITY_PAUSED,
            EVENT_ACTIVITY_STOPPED,
            -> {
                if (cls.isEmpty()) {
                    activeComponents.entries.removeAll { it.value.first == pkg }
                } else {
                    activeComponents.remove(key)
                }
                if (lastResumedPackage == pkg && activeComponents.values.none { it.first == pkg }) {
                    lastResumedPackage = null
                }
            }

            EVENT_SCREEN_NON_INTERACTIVE -> {
                activeComponents.clear()
                lastResumedPackage = null
            }
        }
    }

    val latestActivePkg = activeComponents.values
        .asSequence()
        .filter { (pkg, _) -> pkg !in TRANSIENT_SYSTEM_PACKAGES }
        .maxByOrNull { (_, ts) -> ts }
        ?.first

    if (latestActivePkg != null) {
        return latestActivePkg
    }

    val fallbackPkg = lastResumedPackage
    return if (fallbackPkg != null && fallbackPkg !in TRANSIENT_SYSTEM_PACKAGES) {
        fallbackPkg
    } else {
        null
    }
}

internal const val EVENT_ACTIVITY_RESUMED = 1 // UsageEvents.Event.ACTIVITY_RESUMED / MOVE_TO_FOREGROUND
internal const val EVENT_ACTIVITY_PAUSED = 2 // UsageEvents.Event.ACTIVITY_PAUSED / MOVE_TO_BACKGROUND
internal const val EVENT_ACTIVITY_STOPPED = 23 // UsageEvents.Event.ACTIVITY_STOPPED
internal const val EVENT_SCREEN_NON_INTERACTIVE = 16 // UsageEvents.Event.SCREEN_NON_INTERACTIVE

private val TRANSIENT_SYSTEM_PACKAGES = setOf(
    "android",
    "com.android.systemui",
)

@Singleton
class AndroidForegroundAppDetector @Inject constructor(
    @ApplicationContext private val context: Context,
) : ForegroundAppDetector {

    override fun hasUsageStatsPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        return when (mode) {
            AppOpsManager.MODE_ALLOWED -> true
            AppOpsManager.MODE_DEFAULT -> context.checkCallingOrSelfPermission(
                Manifest.permission.PACKAGE_USAGE_STATS,
            ) == PackageManager.PERMISSION_GRANTED

            else -> false
        }
    }

    override fun isScreenInteractive(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    override fun detectForegroundPackage(): String? {
        if (!hasUsageStatsPermission() || !isScreenInteractive()) {
            return null
        }
        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val nowMs = System.currentTimeMillis()
        val usageEvents = runCatching {
            usageStatsManager.queryEvents((nowMs - LOOKBACK_MS).coerceAtLeast(0L), nowMs)
        }.getOrNull() ?: return null

        val records = ArrayList<UsageEventRecord>()
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            if (!usageEvents.getNextEvent(event)) break
            val pkg = event.packageName ?: continue
            records.add(
                UsageEventRecord(
                    packageName = pkg,
                    className = event.className,
                    eventType = event.eventType,
                    timeStamp = event.timeStamp,
                ),
            )
        }
        return resolveForegroundPackageFromEvents(records)
    }

    override fun resolveAppLabel(packageName: String): String {
        val pm = context.packageManager
        return runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString().trim().ifEmpty { packageName }
        }.getOrDefault(packageName)
    }

    companion object {
        private const val LOOKBACK_MS = 6L * 60L * 60L * 1000L
    }
}
