package com.shofast.app.data.worker

import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.dto.SseEventFrame
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.SecurePrefsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight foreground SSE listener active while the app is open (`Lifecycle.State.STARTED`).
 *
 * When Phone A (e.g. A53) creates, edits, reschedules, or completes a batch targeted for
 * Phone B (e.g. A54), Phone B receives the SSE frame in real time and immediately enqueues
 * a coalesced WorkManager sync + eager pre-download run.
 */
@Singleton
class ForegroundSseSyncManager @Inject constructor(
    private val apiClient: ShoFastApiClient,
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val preDownloadScheduler: PreDownloadScheduler,
) {

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun collectWhileActive(
        debounceMs: Long = DEFAULT_DEBOUNCE_MS,
        reconnect: Boolean = true,
    ) {
        securePrefs.pairingRevisionFlow.collectLatest {
            val deviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() }
            if (deviceId == null || !securePrefs.isPaired()) {
                return@collectLatest
            }
            collectStreamForDevice(
                deviceId = deviceId,
                debounceMs = debounceMs,
                reconnect = reconnect,
            )
        }
    }

    internal suspend fun collectStreamForDevice(
        deviceId: String,
        debounceMs: Long = DEFAULT_DEBOUNCE_MS,
        reconnect: Boolean = true,
    ) {
        preDownloadScheduler.ensurePeriodicSyncScheduled()
        coroutineScope {
            var pendingSyncJob: Job? = null
            try {
                apiClient.streamEvents(reconnect = reconnect).collect { frame ->
                    handleSseFrame(
                        frame = frame,
                        deviceId = deviceId,
                        debounceMs = debounceMs,
                        scheduleCoalescedSync = { reason ->
                            pendingSyncJob?.cancel()
                            pendingSyncJob = launch {
                                if (debounceMs > 0L) {
                                    delay(debounceMs)
                                }
                                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                                    reason = reason,
                                )
                            }
                        },
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Offline or auth error while foregrounded; PeriodicWorkRequest handles background recovery
            }
        }
    }

    private suspend fun handleSseFrame(
        frame: SseEventFrame,
        deviceId: String,
        debounceMs: Long,
        scheduleCoalescedSync: (String) -> Unit,
    ) {
        when (frame.event) {
            EVENT_QUEUE_CREATED,
            EVENT_QUEUE_UPDATED,
            EVENT_QUEUE_DELETED,
            EVENT_BATCH_COMPLETED,
            -> {
                if (debounceMs <= 0L) {
                    preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                        reason = "sse_${frame.event}",
                    )
                } else {
                    scheduleCoalescedSync("sse_${frame.event}")
                }
            }

            EVENT_LOG_CREATED -> {
                runCatching {
                    repository.refreshLogsFromServer(deviceId = deviceId, limit = 50)
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 500L
        const val EVENT_QUEUE_CREATED = "queue.created"
        const val EVENT_QUEUE_UPDATED = "queue.updated"
        const val EVENT_QUEUE_DELETED = "queue.deleted"
        const val EVENT_BATCH_COMPLETED = "batch.completed"
        const val EVENT_LOG_CREATED = "log.created"
    }
}
