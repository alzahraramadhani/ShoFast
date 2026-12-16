package com.shofast.app.domain.autopilot

import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.repository.ShoFastRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Execution handoff invoked by [com.shofast.app.service.AutopilotForegroundService] once
 * the queue item is validated (owned by this device, local MP4 intact) and the device screen
 * is unlocked (Keyguard check passed).
 *
 * Phase 6 binds [Phase6StubAutopilotExecutionHandler]; Phase 7 will replace the binding with
 * WakeActivity + 10-second Floating Overlay + ShoFastAccessibilityService.
 */
interface AutopilotExecutionHandler {
    suspend fun onReadyToExecute(
        itemWithProducts: QueueItemWithProducts,
        triggerSource: String,
    )
}

@Singleton
class Phase6StubAutopilotExecutionHandler @Inject constructor(
    private val notificationHelper: AutopilotNotificationHelper,
    private val repository: ShoFastRepository,
) : AutopilotExecutionHandler {

    override suspend fun onReadyToExecute(
        itemWithProducts: QueueItemWithProducts,
        triggerSource: String,
    ) {
        val item = itemWithProducts.item
        notificationHelper.showPhase6ReadyNotification(item.sequenceNumber)
        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_PHASE6_READY_STUB,
                status = "info",
                message = "Video #${item.sequenceNumber} siap ($triggerSource) — Overlay & Accessibility terhubung di Fase 7.",
                queueItemId = item.id,
            )
        }
        // Explicitly keeps item status as 'ready' and preserves staging MP4 intact for Phase 7.
    }

    companion object {
        const val STEP_PHASE6_READY_STUB = "PHASE6_READY_STUB"
    }
}
