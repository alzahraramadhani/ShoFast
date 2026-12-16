package com.shofast.app.ui.queue

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

enum class QueueFilterTab(val label: String) {
    SCHEDULED("Terjadwal"),
    PROCESSING("Diproses"),
    COMPLETED("Berhasil"),
    FAILED("Gagal"),
}

enum class QueueDeviceFilter(val label: String) {
    THIS_DEVICE("HP Ini"),
    ALL_DEVICES("Semua HP"),
}

data class QueueTabCounts(
    val scheduled: Int = 0,
    val processing: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
) {
    val total: Int
        get() = scheduled + processing + completed + failed

    fun countFor(tab: QueueFilterTab): Int = when (tab) {
        QueueFilterTab.SCHEDULED -> scheduled
        QueueFilterTab.PROCESSING -> processing
        QueueFilterTab.COMPLETED -> completed
        QueueFilterTab.FAILED -> failed
    }
}

data class QueueUiState(
    val isPaired: Boolean = false,
    val currentDeviceId: String? = null,
    val serverBaseUrl: String? = null,
    val deviceFilter: QueueDeviceFilter = QueueDeviceFilter.THIS_DEVICE,
    val selectedTab: QueueFilterTab = QueueFilterTab.SCHEDULED,
    val items: List<QueueItemWithProducts> = emptyList(),
    val tabCounts: QueueTabCounts = QueueTabCounts(),
    val deviceMap: Map<String, PairedDeviceSummary> = emptyMap(),
    val isRefreshing: Boolean = false,
    val busyItemId: String? = null,
    val offlineNotice: String? = null,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
    val promptOpenPermissions: Boolean = false,
    val nowInstant: Instant = Instant.now(),
)

private data class QueueControlsState(
    val deviceFilter: QueueDeviceFilter = QueueDeviceFilter.THIS_DEVICE,
    val selectedTab: QueueFilterTab = QueueFilterTab.SCHEDULED,
    val isRefreshing: Boolean = false,
    val busyItemId: String? = null,
    val offlineNotice: String? = null,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
    val promptOpenPermissions: Boolean = false,
)

@HiltViewModel
class QueueViewModel @Inject constructor(
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val autopilotActionBridge: AutopilotActionBridge,
) : ViewModel() {

    private val controls = MutableStateFlow(QueueControlsState())

    val uiState: StateFlow<QueueUiState> = combine(
        repository.observeAllQueue(),
        repository.observeAllKnownDevices(),
        securePrefs.currentDeviceIdFlow,
        controls,
    ) { allItems, devices, currentDeviceId, ctrl ->
        val deviceScoped = when (ctrl.deviceFilter) {
            QueueDeviceFilter.ALL_DEVICES -> allItems
            QueueDeviceFilter.THIS_DEVICE -> {
                if (currentDeviceId.isNullOrBlank()) {
                    allItems
                } else {
                    allItems.filter { it.item.targetDeviceId == currentDeviceId }
                }
            }
        }

        val counts = QueueTabCounts(
            scheduled = deviceScoped.count { it.item.status in SCHEDULED_STATUSES },
            processing = deviceScoped.count { it.item.status == "processing" },
            completed = deviceScoped.count { it.item.status == "completed" },
            failed = deviceScoped.count { it.item.status in FAILED_STATUSES },
        )

        val filteredByTab = deviceScoped.filter { matchesTab(it.item.status, ctrl.selectedTab) }
        val sortedForTab = when (ctrl.selectedTab) {
            QueueFilterTab.COMPLETED, QueueFilterTab.FAILED -> {
                filteredByTab.sortedByDescending { it.item.updatedAt }
            }

            else -> filteredByTab
        }

        QueueUiState(
            isPaired = securePrefs.isPaired(),
            currentDeviceId = currentDeviceId,
            serverBaseUrl = securePrefs.getServerBaseUrl(),
            deviceFilter = ctrl.deviceFilter,
            selectedTab = ctrl.selectedTab,
            items = sortedForTab,
            tabCounts = counts,
            deviceMap = devices.associateBy { it.id },
            isRefreshing = ctrl.isRefreshing,
            busyItemId = ctrl.busyItemId,
            offlineNotice = ctrl.offlineNotice,
            feedbackMessage = ctrl.feedbackMessage,
            errorMessage = ctrl.errorMessage,
            promptOpenPermissions = ctrl.promptOpenPermissions,
            nowInstant = Instant.now(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = QueueUiState(
            isPaired = securePrefs.isPaired(),
            currentDeviceId = securePrefs.getDeviceId(),
            serverBaseUrl = securePrefs.getServerBaseUrl(),
        ),
    )

    fun selectTab(tab: QueueFilterTab) {
        controls.update { it.copy(selectedTab = tab) }
    }

    fun selectDeviceFilter(filter: QueueDeviceFilter) {
        controls.update { it.copy(deviceFilter = filter) }
    }

    fun refreshFromServer() {
        if (!securePrefs.isPaired()) {
            controls.update { it.copy(isRefreshing = false, offlineNotice = null) }
            return
        }
        viewModelScope.launch {
            controls.update { it.copy(isRefreshing = true, offlineNotice = null) }
            try {
                repository.refreshDevicesFromServer()
                repository.refreshQueueFromServer(deviceId = null)
                autopilotActionBridge.triggerSyncAndPreDownload(reason = "queue_refresh")
                controls.update { it.copy(isRefreshing = false, offlineNotice = null) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                controls.update {
                    it.copy(
                        isRefreshing = false,
                        offlineNotice = "Server sedang offline — menampilkan cache antrean lokal.",
                    )
                }
            }
        }
    }

    fun runNow(context: Context, item: QueueEntity) {
        val result = autopilotActionBridge.requestManualExecution(context, item)
        when (result) {
            is AutopilotLaunchResult.MissingPermissions -> {
                controls.update {
                    it.copy(
                        feedbackMessage = result.message,
                        promptOpenPermissions = true,
                    )
                }
            }

            is AutopilotLaunchResult.PendingLocalMedia -> {
                controls.update {
                    it.copy(
                        feedbackMessage = result.message,
                        promptOpenPermissions = false,
                    )
                }
            }

            is AutopilotLaunchResult.ReadyStub -> {
                controls.update {
                    it.copy(
                        feedbackMessage = result.message,
                        promptOpenPermissions = false,
                    )
                }
            }

            is AutopilotLaunchResult.WrongDevice -> {
                controls.update {
                    it.copy(
                        feedbackMessage = result.message,
                        promptOpenPermissions = false,
                    )
                }
            }
        }
    }

    fun rescheduleRandom(queueId: String) {
        viewModelScope.launch {
            controls.update { it.copy(busyItemId = queueId, errorMessage = null) }
            try {
                val newSlotWib = repository.rescheduleQueueItemRandom(queueId)
                val currentDeviceId = securePrefs.getDeviceId()
                val rescheduledItem = repository.getQueueItemWithProducts(queueId)?.item
                if (rescheduledItem != null &&
                    !currentDeviceId.isNullOrBlank() &&
                    rescheduledItem.targetDeviceId == currentDeviceId
                ) {
                    autopilotActionBridge.scheduleExactAlarm(
                        queueId = queueId,
                        triggerAtMillis = newSlotWib.toInstant().toEpochMilli(),
                    )
                }
                autopilotActionBridge.triggerSyncAndPreDownload(
                    queueId = queueId,
                    reason = "queue_reschedule",
                )
                val formatted = RESCHEDULE_TIME_FORMATTER.format(newSlotWib)
                controls.update {
                    it.copy(
                        busyItemId = null,
                        feedbackMessage = "Dijadwalkan ulang secara acak ke $formatted WIB.",
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal menjadwalkan ulang antrean.",
                        ),
                    )
                }
            }
        }
    }

    fun retryItem(queueId: String) {
        viewModelScope.launch {
            controls.update { it.copy(busyItemId = queueId, errorMessage = null) }
            try {
                val updated = repository.retryQueueItem(queueId)
                autopilotActionBridge.triggerSyncAndPreDownload(
                    queueId = updated.item.id,
                    reason = "queue_retry",
                )
                controls.update {
                    it.copy(
                        busyItemId = null,
                        feedbackMessage = "Video #${updated.item.sequenceNumber} dimasukkan kembali ke antrean.",
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal mengulang antrean (periksa koneksi server).",
                        ),
                    )
                }
            }
        }
    }

    fun deleteItem(context: Context, queueId: String) {
        viewModelScope.launch {
            controls.update { it.copy(busyItemId = queueId, errorMessage = null) }
            try {
                val deleted = repository.deleteQueueItem(queueId)
                autopilotActionBridge.cancelAlarmAndCleanupLocalFiles(
                    context = context,
                    queueId = queueId,
                    localFilePath = deleted?.localFilePath,
                    localThumbnailPath = deleted?.localThumbnailPath,
                )
                val label = deleted?.let { "Video #${it.sequenceNumber}" } ?: "Antrean"
                controls.update {
                    it.copy(
                        busyItemId = null,
                        feedbackMessage = "$label dihapus dari antrean & cache lokal dibersihkan.",
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                controls.update {
                    it.copy(
                        busyItemId = null,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal menghapus antrean dari server.",
                        ),
                    )
                }
            }
        }
    }

    fun clearFeedback() {
        controls.update { it.copy(feedbackMessage = null, promptOpenPermissions = false) }
    }

    fun clearError() {
        controls.update { it.copy(errorMessage = null) }
    }

    companion object {
        private val SCHEDULED_STATUSES = setOf("scheduled", "downloading", "ready")
        private val FAILED_STATUSES = setOf("failed", "cancelled")
        private val RESCHEDULE_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd MMM, HH:mm", Locale("id", "ID"))

        internal fun matchesTab(status: String, tab: QueueFilterTab): Boolean = when (tab) {
            QueueFilterTab.SCHEDULED -> status in SCHEDULED_STATUSES
            QueueFilterTab.PROCESSING -> status == "processing"
            QueueFilterTab.COMPLETED -> status == "completed"
            QueueFilterTab.FAILED -> status in FAILED_STATUSES
        }
    }
}
