package com.shofast.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.repository.ShoFastRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AppShellViewModel @Inject constructor(
    private val repository: ShoFastRepository,
) : ViewModel() {

    val activeQueueCount: StateFlow<Int> = repository.observeActiveQueueCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val unreadErrorCount: StateFlow<Int> = repository.observeUnreadErrorCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val allLogs: StateFlow<List<LogEntity>> = repository.observeRecentLogs(limit = 50)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun acknowledgeAllLogsRead() {
        viewModelScope.launch {
            repository.acknowledgeAllLogsRead()
        }
    }
}
