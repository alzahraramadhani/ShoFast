package com.shofast.app.ui.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.PermissionHealthReport
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import javax.inject.Inject

data class HomeUiState(
    val isPaired: Boolean = false,
    val currentDeviceName: String = "",
    val currentAccountLabel: String = "",
    val serverBaseUrl: String? = null,
    val permissionReport: PermissionHealthReport? = null,
    val nextSchedule: QueueItemWithProducts? = null,
    val recentLogs: List<LogEntity> = emptyList(),
    val allLogs: List<LogEntity> = emptyList(),
    val unreadErrorCount: Int = 0,
    val pendingSyncCount: Int = 0,
    val isRefreshing: Boolean = false,
    val offlineNotice: String? = null,
    val feedbackMessage: String? = null,
    val promptOpenPermissions: Boolean = false,
    val nowInstant: Instant = Instant.now(),
)

private data class HomeTransientState(
    val permissionReport: PermissionHealthReport? = null,
    val isRefreshing: Boolean = false,
    val offlineNotice: String? = null,
    val feedbackMessage: String? = null,
    val promptOpenPermissions: Boolean = false,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val permissionChecker: DevicePermissionChecker,
    private val autopilotActionBridge: AutopilotActionBridge,
) : ViewModel() {

    private var clockProvider: () -> Instant = { Instant.now() }

    private val transientState = MutableStateFlow(HomeTransientState())

    private val tickerFlow = flow {
        while (currentCoroutineContext().isActive) {
            emit(clockProvider())
            delay(COUNTDOWN_REFRESH_MS)
        }
    }

    private val repoFlow = combine(
        securePrefs.currentDeviceIdFlow,
        repository.observeNextScheduledForCurrentDevice(),
        repository.observeRecentLogs(limit = 50),
        repository.observeUnreadErrorCount(),
        repository.observePendingSyncCount(),
    ) { _, nextSchedule, allLogs, unreadCount, pendingSync ->
        RepoSnapshot(
            nextSchedule = nextSchedule,
            allLogs = allLogs,
            unreadErrorCount = unreadCount,
            pendingSyncCount = pendingSync,
        )
    }

    val uiState: StateFlow<HomeUiState> = combine(
        repoFlow,
        transientState,
        tickerFlow,
    ) { repo, transient, now ->
        HomeUiState(
            isPaired = securePrefs.isPaired(),
            currentDeviceName = securePrefs.getDeviceName().orEmpty(),
            currentAccountLabel = securePrefs.getShopeeAccountLabel().orEmpty(),
            serverBaseUrl = securePrefs.getServerBaseUrl(),
            permissionReport = transient.permissionReport,
            nextSchedule = repo.nextSchedule,
            recentLogs = repo.allLogs.take(3),
            allLogs = repo.allLogs,
            unreadErrorCount = repo.unreadErrorCount,
            pendingSyncCount = repo.pendingSyncCount,
            isRefreshing = transient.isRefreshing,
            offlineNotice = transient.offlineNotice,
            feedbackMessage = transient.feedbackMessage,
            promptOpenPermissions = transient.promptOpenPermissions,
            nowInstant = now,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HomeUiState(
            isPaired = securePrefs.isPaired(),
            currentDeviceName = securePrefs.getDeviceName().orEmpty(),
            currentAccountLabel = securePrefs.getShopeeAccountLabel().orEmpty(),
            serverBaseUrl = securePrefs.getServerBaseUrl(),
            nowInstant = clockProvider(),
        ),
    )

    internal fun setClockProviderForTesting(provider: () -> Instant) {
        clockProvider = provider
    }

    fun refreshPermissions(context: Context) {
        val report = permissionChecker.inspect(context)
        transientState.value = transientState.value.copy(permissionReport = report)
    }

    fun refreshFromServer() {
        if (!securePrefs.isPaired()) {
            transientState.value = transientState.value.copy(
                isRefreshing = false,
                offlineNotice = null,
            )
            return
        }
        viewModelScope.launch {
            transientState.value = transientState.value.copy(
                isRefreshing = true,
                offlineNotice = null,
            )
            try {
                val deviceId = securePrefs.getDeviceId()
                repository.refreshQueueFromServer(deviceId = deviceId)
                repository.refreshLogsFromServer(deviceId = deviceId, limit = 50)
                autopilotActionBridge.triggerSyncAndPreDownload(reason = "home_refresh")
                transientState.value = transientState.value.copy(
                    isRefreshing = false,
                    offlineNotice = null,
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Offline-first: keep displaying Room cache gracefully when PC/VPS is unreachable
                transientState.value = transientState.value.copy(
                    isRefreshing = false,
                    offlineNotice = "Server sedang offline — menampilkan cache lokal perangkat.",
                )
            }
        }
    }

    fun triggerManualRun(context: Context) {
        val next = uiState.value.nextSchedule?.item
        if (next == null) {
            transientState.value = transientState.value.copy(
                feedbackMessage = "Belum ada antrean terjadwal yang bisa dijalankan.",
                promptOpenPermissions = false,
            )
            return
        }
        val result = autopilotActionBridge.requestManualExecution(context, next)
        when (result) {
            is AutopilotLaunchResult.MissingPermissions -> {
                transientState.value = transientState.value.copy(
                    feedbackMessage = result.message,
                    promptOpenPermissions = true,
                )
            }

            is AutopilotLaunchResult.PendingLocalMedia -> {
                transientState.value = transientState.value.copy(
                    feedbackMessage = result.message,
                    promptOpenPermissions = false,
                )
            }

            is AutopilotLaunchResult.ReadyStub -> {
                transientState.value = transientState.value.copy(
                    feedbackMessage = result.message,
                    promptOpenPermissions = false,
                )
            }

            is AutopilotLaunchResult.WrongDevice -> {
                transientState.value = transientState.value.copy(
                    feedbackMessage = result.message,
                    promptOpenPermissions = false,
                )
            }
        }
    }

    fun acknowledgeAllLogsRead() {
        viewModelScope.launch {
            repository.acknowledgeAllLogsRead()
        }
    }

    fun clearFeedback() {
        transientState.value = transientState.value.copy(
            feedbackMessage = null,
            promptOpenPermissions = false,
        )
    }

    private data class RepoSnapshot(
        val nextSchedule: QueueItemWithProducts?,
        val allLogs: List<LogEntity>,
        val unreadErrorCount: Int,
        val pendingSyncCount: Int,
    )

    companion object {
        private const val COUNTDOWN_REFRESH_MS = 30_000L
    }
}
