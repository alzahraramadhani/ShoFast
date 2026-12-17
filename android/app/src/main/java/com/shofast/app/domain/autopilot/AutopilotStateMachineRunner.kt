package com.shofast.app.domain.autopilot

import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.repository.ShoFastRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Result returned by [AutopilotStateMachineRunner] after attempting to execute `STATE_1..7`
 * inside `com.shopee.id`.
 */
sealed interface StateMachineExecutionResult {
    data class Completed(
        val attachedProductsCount: Int,
        val totalProductsCount: Int,
    ) : StateMachineExecutionResult

    data class HandoffPending(
        val message: String,
    ) : StateMachineExecutionResult

    data class ZeroProductsAborted(
        val message: String,
    ) : StateMachineExecutionResult

    data class CaptchaOrLoginAborted(
        val keywordMatched: String,
        val redactedNodeDump: String?,
    ) : StateMachineExecutionResult

    data class TransientFailure(
        val stepName: String,
        val reason: String,
        val redactedNodeDump: String? = null,
    ) : StateMachineExecutionResult
}

/**
 * Modular execution runner invoked by [Phase7AutopilotExecutionHandler] once the 10-second
 * countdown overlay finishes (or user taps `[Jalan Sekarang]`).
 *
 * Micro-Step 7.1 binds [Phase7HandoffStateMachineRunner]; Micro-Steps 7.3–7.5 replace the binding
 * with the full `STATE_1..7` `ShoFastAccessibilityService` state machine.
 */
interface AutopilotStateMachineRunner {
    suspend fun executeUpload(
        itemWithProducts: QueueItemWithProducts,
        onStepProgress: suspend (step: Int, totalSteps: Int, label: String) -> Unit,
    ): StateMachineExecutionResult
}

@Singleton
class Phase7HandoffStateMachineRunner @Inject constructor(
    private val repository: ShoFastRepository,
) : AutopilotStateMachineRunner {

    override suspend fun executeUpload(
        itemWithProducts: QueueItemWithProducts,
        onStepProgress: suspend (step: Int, totalSteps: Int, label: String) -> Unit,
    ): StateMachineExecutionResult {
        val item = itemWithProducts.item
        onStepProgress(1, OverlayCountdownManager.TOTAL_AUTOPILOT_STEPS, "Menunggu engine Accessibility...")
        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_OVERLAY_READY_HANDOFF,
                status = "info",
                message = "Countdown Video #${item.sequenceNumber} selesai — menunggu modul Accessibility State Machine.",
                queueItemId = item.id,
            )
        }
        return StateMachineExecutionResult.HandoffPending(
            message = "Overlay countdown selesai untuk Video #${item.sequenceNumber}.",
        )
    }

    companion object {
        const val STEP_OVERLAY_READY_HANDOFF = "OVERLAY_READY_HANDOFF"
    }
}
