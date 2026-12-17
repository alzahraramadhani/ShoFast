package com.shofast.app.domain.accessibility

import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.domain.autopilot.AutopilotStateMachineRunner
import com.shofast.app.domain.autopilot.OverlayCountdownManager
import com.shofast.app.domain.autopilot.StateMachineExecutionResult
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class StateMachineTimeouts(
    val state1LaunchShopeeMs: Long = 25_000L,
    val state2PickGalleryMs: Long = 25_000L,
    val state3VideoEditorMs: Long = 20_000L,
    val state4InputCaptionMs: Long = 20_000L,
    val state5PerProductMs: Long = 30_000L,
    val state6SafetyCheckMs: Long = 10_000L,
    val state7PostVerifyMs: Long = 60_000L,
    val pollIntervalMs: Long = 500L,
    val jitSettleDelayMs: Long = MediaStoreHelper.DEFAULT_JIT_SETTLE_DELAY_MS,
)

/**
 * ShoFast Accessibility State Machine for `com.shopee.id` (Indonesian primary + EN fallback).
 *
 * Micro-Step 7.3 implements `STATE_1` through `STATE_4` with per-state Watchdog Timers,
 * humanized delays (`1.8s–4.2s`) on every transition, JIT MediaStore publish (T-3s) before
 * opening Gallery, untouched `Suara Asli`, and `ACTION_SET_TEXT`-first caption entry (S10).
 *
 * Micro-Step 7.4 extends this engine with `STATE_5` (1–6 products partial-failure policy),
 * `STATE_6` (social-share OFF safety check), and `STATE_7` (Post & Verify + cleanup).
 */
@Singleton
class AutopilotStateMachine internal constructor(
    private val bridge: ShopeeAutomationBridge,
    private val humanizer: Humanizer,
    private val mediaStoreHelper: MediaStoreHelper,
    private val repository: ShoFastRepository,
    private val timeouts: StateMachineTimeouts,
) : AutopilotStateMachineRunner {

    @Inject
    constructor(
        bridge: ShopeeAutomationBridge,
        humanizer: Humanizer,
        mediaStoreHelper: MediaStoreHelper,
        repository: ShoFastRepository,
    ) : this(
        bridge = bridge,
        humanizer = humanizer,
        mediaStoreHelper = mediaStoreHelper,
        repository = repository,
        timeouts = StateMachineTimeouts(),
    )

    override suspend fun executeUpload(
        itemWithProducts: QueueItemWithProducts,
        onStepProgress: suspend (step: Int, totalSteps: Int, label: String) -> Unit,
    ): StateMachineExecutionResult {
        val item = itemWithProducts.item

        if (!bridge.isServiceConnected()) {
            return StateMachineExecutionResult.TransientFailure(
                stepName = STEP_STATE_1_LAUNCH_SHOPEE,
                reason = "Accessibility Service ShoFast belum terhubung saat memulai eksekusi.",
            )
        }

        // STATE 1 — Launch Shopee, dismiss promo popups, tap Video tab -> tap (+) Create
        onStepProgress(1, TOTAL_STEPS, "Membuka Shopee Video...")
        runState1LaunchShopee()?.let { return it }

        // STATE 2 — JIT MediaStore Publish (T-3s) -> Galeri -> Video tab -> Top-Left #1 -> Lanjutkan
        onStepProgress(2, TOTAL_STEPS, "Memilih Video #1 Galeri...")
        runState2PickGalleryVideo(item.id, item.localFilePath)?.let { return it }

        // STATE 3 — Video Editor: preserve Suara Asli untouched -> Lanjutkan
        onStepProgress(3, TOTAL_STEPS, "Editor Video (Suara Asli)...")
        runState3VideoEditor()?.let { return it }

        // STATE 4 — Input Caption & Hashtags via ACTION_SET_TEXT (S10) + dismiss soft keyboard
        onStepProgress(4, TOTAL_STEPS, "Mengisi Caption & Hashtag...")
        val captionPayload = buildCaptionPayload(item.captionText, item.hashtags)
        runState4InputCaption(captionPayload)?.let { return it }

        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_STATE_4_INPUT_CAPTION,
                status = "info",
                message = "Video #${item.sequenceNumber} selesai persiapan STATE_1..4 (Caption terisi).",
                queueItemId = item.id,
            )
        }

        return StateMachineExecutionResult.HandoffPending(
            message = "STATE_1..4 selesai untuk Video #${item.sequenceNumber}; STATE_5..7 terhubung di Micro-Step 7.4.",
        )
    }

    internal suspend fun runState1LaunchShopee(): StateMachineExecutionResult? {
        if (!bridge.launchShopeeApp()) {
            return StateMachineExecutionResult.TransientFailure(
                stepName = STEP_STATE_1_LAUNCH_SHOPEE,
                reason = "Aplikasi Shopee (com.shopee.id) tidak ditemukan atau gagal dibuka.",
            )
        }

        val completed = withTimeoutOrNull(timeouts.state1LaunchShopeeMs) {
            var tappedVideoTab = false
            var tappedCreateButton = false
            var dismissedPopupCount = 0

            while (true) {
                val snapshot = bridge.getCurrentSnapshot()
                if (snapshot == null || snapshot.packageName != ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                // Already on Shopee Video camera screen -> STATE 1 complete!
                if (NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.CAMERA_GALLERY_BUTTON) != null) {
                    return@withTimeoutOrNull true
                }

                // Dismiss blocking promo/voucher/ad popup before navigating
                if (dismissedPopupCount < MAX_PROMO_POPUP_DISMISSALS) {
                    val popupClose = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.PROMO_POPUP_DISMISS)
                    if (popupClose != null) {
                        humanizer.humanDelay()
                        bridge.clickNode(popupClose.actionTarget)
                        dismissedPopupCount++
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // If Create (+) button is visible, tap it to open camera/upload flow
                if (!tappedCreateButton) {
                    val createBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.VIDEO_CREATE_BUTTON)
                    if (createBtn != null) {
                        humanizer.humanDelay()
                        if (bridge.clickNode(createBtn.actionTarget)) {
                            tappedCreateButton = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // Tap bottom navigation Video / Live & Video tab
                if (!tappedVideoTab) {
                    val videoTab = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.HOME_VIDEO_TAB)
                    if (videoTab != null) {
                        humanizer.humanDelay()
                        if (bridge.clickNode(videoTab.actionTarget)) {
                            tappedVideoTab = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // If create was tapped and we're waiting for camera/gallery to render
                if (tappedCreateButton) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    val refreshed = bridge.getCurrentSnapshot()
                    if (refreshed != null && NodeFinder.findFirst(refreshed, ShopeeSelectorRegistry.CAMERA_GALLERY_BUTTON) != null) {
                        return@withTimeoutOrNull true
                    }
                } else {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        return if (completed == true) {
            null
        } else {
            buildWatchdogFailure(
                stepName = STEP_STATE_1_LAUNCH_SHOPEE,
                reason = "Watchdog timeout (${timeouts.state1LaunchShopeeMs / 1000}s) saat membuka Shopee Video & tombol Buat Video.",
            )
        }
    }

    internal suspend fun runState2PickGalleryVideo(
        queueId: String,
        localFilePath: String?,
    ): StateMachineExecutionResult? {
        val rawPath = localFilePath?.trim().orEmpty()
        val stagingFile = if (rawPath.isNotEmpty()) File(rawPath) else null
        if (stagingFile == null || !mediaStoreHelper.isInsideAppSandbox(stagingFile) || !stagingFile.exists()) {
            return StateMachineExecutionResult.TransientFailure(
                stepName = STEP_STATE_2_PICK_GALLERY_VIDEO,
                reason = "File staging MP4 lokal tidak ditemukan sebelum JIT MediaStore Publish.",
            )
        }

        // Publish Just-in-Time (IS_PENDING = 1 -> 0 + 3s settle delay) BEFORE opening Shopee Gallery
        // so DATE_ADDED/DATE_MODIFIED guarantees position #1 (top-left) on Android 11–14.
        val publishError = runCatching {
            mediaStoreHelper.publishJustInTimeToMediaStore(
                queueId = queueId,
                stagingFile = stagingFile,
                settleDelayMs = timeouts.jitSettleDelayMs,
            )
        }.exceptionOrNull()
        if (publishError != null) {
            return StateMachineExecutionResult.TransientFailure(
                stepName = STEP_STATE_2_PICK_GALLERY_VIDEO,
                reason = "Gagal publikasi JIT MediaStore: ${publishError.message ?: "IO error"}",
            )
        }

        val completed = withTimeoutOrNull(timeouts.state2PickGalleryMs) {
            var openedGallery = false
            var tappedVideoTab = false
            var selectedVideoTile = false

            while (true) {
                val snapshot = bridge.getCurrentSnapshot()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                // If we already transitioned into Video Editor, STATE 2 is complete
                if (selectedVideoTile && NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.VIDEO_EDITOR_SCREEN_CUES) != null) {
                    return@withTimeoutOrNull true
                }

                // Step 2a: Tap Galeri / Unggah from Camera screen
                if (!openedGallery) {
                    val galleryBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.CAMERA_GALLERY_BUTTON)
                    if (galleryBtn != null) {
                        humanizer.humanDelay()
                        if (bridge.clickNode(galleryBtn.actionTarget)) {
                            openedGallery = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                    // If Gallery grid is already visible directly, proceed
                    if (NodeFinder.findTopLeftGalleryVideoItem(snapshot) != null) {
                        openedGallery = true
                    } else {
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // Step 2b: Optional Video filter tab inside gallery picker
                if (!tappedVideoTab && !selectedVideoTile) {
                    val videoTab = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.GALLERY_VIDEO_TAB)
                    if (videoTab != null) {
                        humanizer.humanDelay()
                        bridge.clickNode(videoTab.actionTarget)
                        tappedVideoTab = true
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                    tappedVideoTab = true
                }

                // Step 2c: Select top-left (index 0) video tile
                if (!selectedVideoTile) {
                    val topLeftVideo = NodeFinder.findTopLeftGalleryVideoItem(snapshot)
                    if (topLeftVideo != null) {
                        humanizer.humanDelay()
                        if (bridge.clickNode(topLeftVideo)) {
                            selectedVideoTile = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // Step 2d: Tap Lanjutkan / Berikutnya after picking video #1
                if (selectedVideoTile) {
                    val nextBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.EDITOR_NEXT_BUTTON)
                    if (nextBtn != null) {
                        humanizer.humanDelay()
                        if (bridge.clickNode(nextBtn.actionTarget)) {
                            return@withTimeoutOrNull true
                        }
                    }
                }

                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        return if (completed == true) {
            null
        } else {
            buildWatchdogFailure(
                stepName = STEP_STATE_2_PICK_GALLERY_VIDEO,
                reason = "Watchdog timeout (${timeouts.state2PickGalleryMs / 1000}s) saat memilih Video #1 di Galeri Shopee.",
            )
        }
    }

    internal suspend fun runState3VideoEditor(): StateMachineExecutionResult? {
        val completed = withTimeoutOrNull(timeouts.state3VideoEditorMs) {
            while (true) {
                val snapshot = bridge.getCurrentSnapshot()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                // If Shopee jumped directly to Post Details (caption field visible), STATE 3 is already done
                if (NodeFinder.findEditableInput(snapshot, ShopeeSelectorRegistry.CAPTION_INPUT_FIELD) != null &&
                    NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.VIDEO_EDITOR_SCREEN_CUES) == null
                ) {
                    return@withTimeoutOrNull true
                }

                // Keep Suara Asli untouched — tap Lanjutkan / Berikutnya directly
                val nextBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.EDITOR_NEXT_BUTTON)
                if (nextBtn != null) {
                    humanizer.humanDelay()
                    if (bridge.clickNode(nextBtn.actionTarget)) {
                        return@withTimeoutOrNull true
                    }
                }

                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        return if (completed == true) {
            null
        } else {
            buildWatchdogFailure(
                stepName = STEP_STATE_3_VIDEO_EDITOR,
                reason = "Watchdog timeout (${timeouts.state3VideoEditorMs / 1000}s) di layar Editor Video (Suara Asli).",
            )
        }
    }

    internal suspend fun runState4InputCaption(captionPayload: String): StateMachineExecutionResult? {
        val completed = withTimeoutOrNull(timeouts.state4InputCaptionMs) {
            var captionApplied = false

            while (true) {
                val snapshot = bridge.getCurrentSnapshot()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                if (!captionApplied) {
                    val captionField = NodeFinder.findEditableInput(snapshot, ShopeeSelectorRegistry.CAPTION_INPUT_FIELD)
                    if (captionField != null) {
                        humanizer.humanDelay()
                        val ok = if (captionPayload.isEmpty()) {
                            true
                        } else {
                            bridge.setTextOnNode(captionField, captionPayload)
                        }
                        if (ok) {
                            captionApplied = true
                            humanizer.humanDelay()
                            // Dismiss soft keyboard if Add Product / Posting buttons are hidden behind IME
                            val postSnapshot = bridge.getCurrentSnapshot()
                            val bottomActionsVisible = postSnapshot != null && (
                                NodeFinder.findFirst(postSnapshot, ShopeeSelectorRegistry.ADD_PRODUCT_ENTRY_BUTTON) != null ||
                                    NodeFinder.findFirst(postSnapshot, ShopeeSelectorRegistry.FINAL_POST_BUTTON) != null
                                )
                            if (!bottomActionsVisible) {
                                bridge.performBack()
                                humanizer.humanDelay(minMs = 900L, maxMs = 1_500L)
                            }
                            return@withTimeoutOrNull true
                        }
                    }
                }

                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        return if (completed == true) {
            null
        } else {
            buildWatchdogFailure(
                stepName = STEP_STATE_4_INPUT_CAPTION,
                reason = "Watchdog timeout (${timeouts.state4InputCaptionMs / 1000}s) saat mengisi Caption & Hashtag.",
            )
        }
    }

    private fun buildWatchdogFailure(
        stepName: String,
        reason: String,
    ): StateMachineExecutionResult.TransientFailure {
        val dump = NodeFinder.dumpRedactedNodeTree(bridge.getCurrentSnapshot())
        return StateMachineExecutionResult.TransientFailure(
            stepName = stepName,
            reason = reason,
            redactedNodeDump = dump,
        )
    }

    companion object {
        const val TOTAL_STEPS = OverlayCountdownManager.TOTAL_AUTOPILOT_STEPS
        private const val MAX_PROMO_POPUP_DISMISSALS = 3

        const val STEP_STATE_1_LAUNCH_SHOPEE = "STATE_1_LAUNCH_SHOPEE"
        const val STEP_STATE_2_PICK_GALLERY_VIDEO = "STATE_2_PICK_GALLERY_VIDEO"
        const val STEP_STATE_3_VIDEO_EDITOR = "STATE_3_VIDEO_EDITOR"
        const val STEP_STATE_4_INPUT_CAPTION = "STATE_4_INPUT_CAPTION"

        /**
         * Formats `caption_text + " " + hashtags.joinToString(" ")`, ensuring each hashtag
         * has a single leading `#` and no duplicate whitespace.
         */
        fun buildCaptionPayload(captionText: String, hashtags: List<String>): String {
            val cleanCaption = captionText.trim()
            val cleanTags = hashtags
                .map { it.trim().trimStart('#').trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .map { "#$it" }
            val tagsJoined = cleanTags.joinToString(" ")
            return when {
                cleanCaption.isNotEmpty() && tagsJoined.isNotEmpty() -> "$cleanCaption $tagsJoined"
                cleanCaption.isNotEmpty() -> cleanCaption
                else -> tagsJoined
            }
        }
    }
}
