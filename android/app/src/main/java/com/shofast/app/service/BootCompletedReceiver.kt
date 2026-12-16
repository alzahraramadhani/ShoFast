package com.shofast.app.service

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Restores all Room-persisted ExactAlarms, recovers crashed `processing` items, sweeps orphaned
 * public JIT MediaStore files, and re-ensures the 15-minute periodic sync after:
 * - Device reboot (`BOOT_COMPLETED`)
 * - APK upgrade/reinstall (`MY_PACKAGE_REPLACED`)
 * - Exact Alarm permission grant (`SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`)
 */
@AndroidEntryPoint
class BootCompletedReceiver : BroadcastReceiver() {

    @Inject
    lateinit var exactAlarmScheduler: ExactAlarmScheduler

    @Inject
    lateinit var preDownloadScheduler: PreDownloadScheduler

    @Inject
    lateinit var mediaStoreHelper: MediaStoreHelper

    @Inject
    lateinit var securePrefs: SecurePrefsManager

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                handleSystemEvent(action)
            } catch (_: Exception) {
                // Keep boot recovery resilient
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal suspend fun handleSystemEvent(action: String) {
        // Sweep any orphaned public Movies/ShoFast/sf_* files left over if device rebooted mid-upload
        val activeIds = AutopilotForegroundService.currentActiveQueueId()?.let { setOf(it) } ?: emptySet()
        runCatching {
            mediaStoreHelper.sweepOrphanedPublishedShoFastMedia(activeQueueIds = activeIds)
        }

        exactAlarmScheduler.reconcileAlarmsForCurrentDevice(reason = action)

        if (securePrefs.isPaired()) {
            preDownloadScheduler.ensurePeriodicSyncScheduled()
        }
    }

    companion object {
        val SUPPORTED_ACTIONS: Set<String> = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
