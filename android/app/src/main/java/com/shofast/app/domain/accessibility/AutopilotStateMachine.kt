package com.shofast.app.domain.accessibility

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.autopilot.AutopilotStateMachineRunner
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import com.shofast.app.domain.autopilot.OverlayCountdownManager
import com.shofast.app.domain.autopilot.StateMachineExecutionResult
import com.shofast.app.service.ShoFastAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

data class StateMachineTimeouts(
    val state1LaunchShopeeMs: Long = 25_000L,
    val state2PickGalleryMs: Long = 25_000L,
    val state3VideoEditorMs: Long = 20_000L,
    val state4InputCaptionMs: Long = 20_000L,
    val state5OpenPickerMs: Long = 20_000L,
    val state5PerProductMs: Long = 30_000L,
    val state5SearchResultMinDelayMs: Long = 2_500L,
    val state5SearchResultMaxDelayMs: Long = 3_500L,
    val state6SafetyCheckMs: Long = 10_000L,
    val state7PostVerifyMs: Long = 60_000L,
    val pollIntervalMs: Long = 500L,
    val jitSettleDelayMs: Long = MediaStoreHelper.DEFAULT_JIT_SETTLE_DELAY_MS,
)

/**
 * Complete ShoFast Accessibility State Machine (`STATE_1` through `STATE_7`) for `com.shopee.id`
 * (Indonesian primary + English fallback selectors).
 *
 * - `STATE_1`–`STATE_4`: Launch Shopee + dismiss promo popups, JIT MediaStore publish (T-3s) +
 *   pick top-left Video #1, preserve `Suara Asli` untouched, fill Caption + Hashtags via `ACTION_SET_TEXT`.
 * - `STATE_5`: Attach 1–6 affiliate products with Partial-Failure Policy (`>= 1` continues + logs
 *   `warning` for skipped products; `0` attached when picker loaded cleanly aborts immediately with
 *   NO auto-retry so video is never posted without affiliate basket).
 * - `STATE_6`: Pre-post safety check forcing all external social share toggles (WA/IG/FB/TikTok) `OFF`.
 * - `STATE_7`: Tap `Posting`, verify upload confirmation (60s watchdog), mark `completed` offline-first,
 *   cancel alarm, delete MediaStore + staging MP4 (`cleanupAfterPost`), and exit Shopee cleanly.
 */
@Singleton
class AutopilotStateMachine internal constructor(
    private val bridge: ShopeeAutomationBridge,
    private val humanizer: Humanizer,
    private val mediaStoreHelper: MediaStoreHelper,
    private val repository: ShoFastRepository,
    private val deviceSettingsDao: DeviceSettingsDao? = null,
    private val exactAlarmScheduler: ExactAlarmScheduler? = null,
    private val preDownloadScheduler: PreDownloadScheduler? = null,
    private val clockProvider: () -> Instant = { Instant.now() },
    private val timeouts: StateMachineTimeouts = StateMachineTimeouts(),
) : AutopilotStateMachineRunner {

    @Inject
    constructor(
        bridge: ShopeeAutomationBridge,
        humanizer: Humanizer,
        mediaStoreHelper: MediaStoreHelper,
        repository: ShoFastRepository,
        deviceSettingsDao: DeviceSettingsDao,
        exactAlarmScheduler: ExactAlarmScheduler,
        preDownloadScheduler: PreDownloadScheduler,
    ) : this(
        bridge = bridge,
        humanizer = humanizer,
        mediaStoreHelper = mediaStoreHelper,
        repository = repository,
        deviceSettingsDao = deviceSettingsDao,
        exactAlarmScheduler = exactAlarmScheduler,
        preDownloadScheduler = preDownloadScheduler,
        clockProvider = { Instant.now() },
        timeouts = StateMachineTimeouts(),
    )

    private class CaptchaOrLoginAbortException(
        val detection: CaptchaLoginDetection,
        val redactedNodeDump: String,
    ) : Exception("Captcha/Login detected: ${detection.matchedKeyword}")

    private val asyncCaptchaAlertRef = AtomicReference<CaptchaOrLoginAbortException?>(null)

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

        asyncCaptchaAlertRef.set(null)
        ShoFastAccessibilityService.setActiveEventListener { liveSnapshot ->
            val detected = CaptchaLoginDetector.detect(liveSnapshot)
            if (detected != null) {
                asyncCaptchaAlertRef.compareAndSet(
                    null,
                    CaptchaOrLoginAbortException(
                        detection = detected,
                        redactedNodeDump = NodeFinder.dumpRedactedNodeTree(liveSnapshot),
                    ),
                )
            }
        }

        return try {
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

            // STATE 5 — Attach 1..6 affiliate products (partial-failure policy: >=1 proceed, 0 abort)
            onStepProgress(5, TOTAL_STEPS, "Menyematkan Keranjang Produk...")
            val products = itemWithProducts.sortedProducts.take(MAX_PRODUCTS_PER_VIDEO)
            val state5Outcome = runState5AttachProducts(
                queueId = item.id,
                sequenceNumber = item.sequenceNumber,
                products = products,
            )
            val attachedCount = when (state5Outcome) {
                is State5Outcome.Attached -> state5Outcome.attachedCount
                is State5Outcome.Failure -> return state5Outcome.result
            }

            // STATE 6 — Pre-post safety check: force all external social-share toggles (WA/IG/FB) OFF
            onStepProgress(6, TOTAL_STEPS, "Cek Keamanan Share Sosmed...")
            runState6PrePostSafetyCheck()?.let { return it }

            // STATE 7 — Tap Posting, verify confirmation (60s), mark completed, cleanup MP4 & exit
            onStepProgress(7, TOTAL_STEPS, "Posting & Verifikasi...")
            runState7PostAndVerify(
                itemWithProducts = itemWithProducts,
                attachedProductsCount = attachedCount,
                totalProductsCount = products.size,
            )
        } catch (abort: CaptchaOrLoginAbortException) {
            // Instant zero-touch abort — NO clicks, NO back presses, NO auto-retry!
            StateMachineExecutionResult.CaptchaOrLoginAborted(
                keywordMatched = abort.detection.matchedKeyword,
                redactedNodeDump = abort.redactedNodeDump,
            )
        } finally {
            ShoFastAccessibilityService.setActiveEventListener(null)
            asyncCaptchaAlertRef.set(null)
        }
    }

    /**
     * Reads the current window snapshot and runs the global Captcha/Login detector BEFORE
     * any interaction is attempted. Throws [CaptchaOrLoginAbortException] immediately for
     * guaranteed zero-touch abort across all states (`STATE_1..7`).
     */
    private fun inspectSnapshotOrAbort(): UiNodeSnapshot? {
        asyncCaptchaAlertRef.get()?.let { throw it }
        val snapshot = bridge.getCurrentSnapshot()
        val detection = CaptchaLoginDetector.detect(snapshot)
        if (detection != null) {
            throw CaptchaOrLoginAbortException(
                detection = detection,
                redactedNodeDump = NodeFinder.dumpRedactedNodeTree(snapshot),
            )
        }
        return snapshot
    }

    private suspend fun humanDelayAndCheckCaptcha(
        minMs: Long = Humanizer.DEFAULT_MIN_DELAY_MS,
        maxMs: Long = Humanizer.DEFAULT_MAX_DELAY_MS,
    ) {
        humanizer.humanDelay(minMs = minMs, maxMs = maxMs)
        inspectSnapshotOrAbort()
    }

    private suspend fun safeClickNode(target: UiNodeSnapshot): Boolean {
        inspectSnapshotOrAbort()
        return bridge.clickNode(target)
    }

    private suspend fun safeSetTextOnNode(target: UiNodeSnapshot, text: String): Boolean {
        inspectSnapshotOrAbort()
        return bridge.setTextOnNode(target, text)
    }

    private fun safePerformBack(): Boolean {
        inspectSnapshotOrAbort()
        return bridge.performBack()
    }

    internal sealed interface State5Outcome {
        data class Attached(val attachedCount: Int) : State5Outcome
        data class Failure(val result: StateMachineExecutionResult) : State5Outcome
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
            var unmatchedNonHomePolls = 0
            var backRecoveryCount = 0

            while (true) {
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null || snapshot.packageName != ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                // Already on Shopee Video camera screen -> STATE 1 complete!
                if (NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.CAMERA_GALLERY_BUTTON) != null) {
                    return@withTimeoutOrNull true
                }

                // Dismiss blocking promo/voucher/ad popup (text/id match or structural visual X icon)
                if (dismissedPopupCount < MAX_PROMO_POPUP_DISMISSALS) {
                    val popupCloseTarget = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.PROMO_POPUP_DISMISS)?.actionTarget
                        ?: NodeFinder.findVisualPromoPopupCloseButton(snapshot)
                    if (popupCloseTarget != null) {
                        humanDelayAndCheckCaptcha()
                        safeClickNode(popupCloseTarget)
                        dismissedPopupCount++
                        unmatchedNonHomePolls = 0
                        // Reset tap flags in case a late popup intercepted a previous tap
                        tappedVideoTab = false
                        tappedCreateButton = false
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // If Create (+) button is visible, tap it to open camera/upload flow
                if (!tappedCreateButton) {
                    val createBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.VIDEO_CREATE_BUTTON)
                    if (createBtn != null) {
                        unmatchedNonHomePolls = 0
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(createBtn.actionTarget)) {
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
                        unmatchedNonHomePolls = 0
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(videoTab.actionTarget)) {
                            tappedVideoTab = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // Recover from full-screen Shopee promo/landing pages (e.g. "Panen Komisi Video EKSTRA +5%")
                // that hijacked launch outside home_view and lack any Video/Create/X node
                val onHomeContainer = hasShopeeHomeViewContainer(snapshot)
                if (!onHomeContainer && backRecoveryCount < MAX_PROMO_BACK_RECOVERIES) {
                    unmatchedNonHomePolls++
                    if (unmatchedNonHomePolls >= 2) {
                        humanDelayAndCheckCaptcha()
                        safePerformBack()
                        backRecoveryCount++
                        unmatchedNonHomePolls = 0
                        tappedVideoTab = false
                        tappedCreateButton = false
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                } else {
                    unmatchedNonHomePolls = 0
                }

                // If create was tapped and we're waiting for camera/gallery to render
                if (tappedCreateButton) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    val refreshed = inspectSnapshotOrAbort()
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
        try {
            mediaStoreHelper.publishJustInTimeToMediaStore(
                queueId = queueId,
                stagingFile = stagingFile,
                settleDelayMs = timeouts.jitSettleDelayMs,
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (publishError: Exception) {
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
                yield()
                val snapshot = inspectSnapshotOrAbort()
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
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(galleryBtn.actionTarget)) {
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

                // Step 2b: Optional Video filter tab inside gallery picker.
                // Wait until either the Video tab OR the gallery grid itself has rendered so we
                // never skip the Video tab while the gallery screen is still animating open.
                if (!tappedVideoTab && !selectedVideoTile) {
                    val videoTab = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.GALLERY_VIDEO_TAB)
                    if (videoTab != null) {
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(videoTab.actionTarget)) {
                            tappedVideoTab = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                    if (NodeFinder.findTopLeftGalleryVideoItem(snapshot) != null) {
                        tappedVideoTab = true
                    } else {
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                // Step 2c: Select top-left (index 0) video tile
                if (!selectedVideoTile) {
                    val topLeftVideo = NodeFinder.findTopLeftGalleryVideoItem(snapshot)
                    if (topLeftVideo != null) {
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(topLeftVideo)) {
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
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(nextBtn.actionTarget)) {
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
                yield()
                val snapshot = inspectSnapshotOrAbort()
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
                    humanDelayAndCheckCaptcha()
                    if (safeClickNode(nextBtn.actionTarget)) {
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
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                if (!captionApplied) {
                    val captionField = NodeFinder.findEditableInput(snapshot, ShopeeSelectorRegistry.CAPTION_INPUT_FIELD)
                    if (captionField != null) {
                        humanDelayAndCheckCaptcha()
                        val ok = if (captionPayload.isEmpty()) {
                            true
                        } else {
                            safeSetTextOnNode(captionField, captionPayload)
                        }
                        if (ok) {
                            captionApplied = true
                            humanDelayAndCheckCaptcha()
                            // Dismiss soft keyboard if Add Product / Posting buttons are hidden behind IME
                            val postSnapshot = inspectSnapshotOrAbort()
                            val bottomActionsVisible = postSnapshot != null && (
                                NodeFinder.findFirst(postSnapshot, ShopeeSelectorRegistry.ADD_PRODUCT_ENTRY_BUTTON) != null ||
                                    NodeFinder.findFirst(postSnapshot, ShopeeSelectorRegistry.FINAL_POST_BUTTON) != null
                                )
                            if (postSnapshot != null && !bottomActionsVisible) {
                                safePerformBack()
                                humanDelayAndCheckCaptcha()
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

    internal suspend fun runState5AttachProducts(
        queueId: String,
        sequenceNumber: Long,
        products: List<ProductEntity>,
    ): State5Outcome {
        if (products.isEmpty()) {
            return State5Outcome.Failure(
                StateMachineExecutionResult.ZeroProductsAborted(
                    message = "Video #$sequenceNumber tidak memiliki produk affiliate (0 produk) — upload dibatalkan.",
                ),
            )
        }

        // Step 5a: Open Product Picker UI and confirm search input loads cleanly
        val pickerLoaded = withTimeoutOrNull(timeouts.state5OpenPickerMs) {
            var tappedEntry = false
            while (true) {
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                // Picker search input is visible -> loaded cleanly!
                if (NodeFinder.findEditableInput(snapshot, ShopeeSelectorRegistry.PRODUCT_SEARCH_INPUT) != null &&
                    NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.ADD_PRODUCT_ENTRY_BUTTON) == null
                ) {
                    return@withTimeoutOrNull true
                }

                if (!tappedEntry) {
                    val addBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.ADD_PRODUCT_ENTRY_BUTTON)
                    if (addBtn != null) {
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(addBtn.actionTarget)) {
                            tappedEntry = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                }

                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        if (pickerLoaded != true) {
            return State5Outcome.Failure(
                buildWatchdogFailure(
                    stepName = STEP_STATE_5_ATTACH_PRODUCTS,
                    reason = "Watchdog timeout (${timeouts.state5OpenPickerMs / 1000}s) saat membuka layar pencarian produk Shopee.",
                ),
            )
        }

        // Step 5b: Loop 1..6 products (each guarded by 30s per-product watchdog)
        var attachedCount = 0
        var uiTimeoutCount = 0

        for ((index, product) in products.withIndex()) {
            val queries = buildProductSearchQueries(product)
            if (queries.isEmpty()) {
                runCatching {
                    repository.recordLocalLogOfflineFirst(
                        stepName = STEP_STATE_5_PRODUCT_SKIPPED,
                        status = "warning",
                        message = "Produk #${index + 1}/${products.size} tidak memiliki URL atau nama produk valid untuk Video #$sequenceNumber — dilewati.",
                        queueItemId = queueId,
                    )
                }
                continue
            }

            var productAttached = false

            val outcome = withTimeoutOrNull(timeouts.state5PerProductMs) {
                var hadCleanSearchAttempt = false
                for (query in queries) {
                    // Wait cleanly inside the 30s per-product watchdog for the search EditText to be ready
                    var searchInput: UiNodeSnapshot? = null
                    while (searchInput == null) {
                        yield()
                        val preSearchSnap = inspectSnapshotOrAbort()
                        if (preSearchSnap != null) {
                            searchInput = NodeFinder.findEditableInput(
                                preSearchSnap,
                                ShopeeSelectorRegistry.PRODUCT_SEARCH_INPUT,
                            )
                        }
                        if (searchInput == null) {
                            bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        }
                    }

                    humanDelayAndCheckCaptcha()
                    val textEntered = safeSetTextOnNode(searchInput, query)
                    if (!textEntered) continue

                    // Tap submit button if present on this Shopee version (humanized + Captcha-guarded)
                    val afterTextSnap = inspectSnapshotOrAbort()
                    if (afterTextSnap != null) {
                        val submitBtn = NodeFinder.findFirst(afterTextSnap, ShopeeSelectorRegistry.PRODUCT_SEARCH_SUBMIT)
                        if (submitBtn != null && submitBtn.actionTarget.nodePath != searchInput.nodePath) {
                            humanDelayAndCheckCaptcha()
                            safeClickNode(submitBtn.actionTarget)
                        }
                    }

                    // Wait 2.5–3.5s humanized delay for Shopee search results to load
                    humanDelayAndCheckCaptcha(
                        minMs = timeouts.state5SearchResultMinDelayMs,
                        maxMs = timeouts.state5SearchResultMaxDelayMs,
                    )
                    hadCleanSearchAttempt = true

                    val resultsSnap = inspectSnapshotOrAbort() ?: continue
                    val addResultBtn = NodeFinder.findFirst(
                        resultsSnap,
                        ShopeeSelectorRegistry.PRODUCT_ADD_RESULT_BUTTON,
                    )
                    if (addResultBtn != null && addResultBtn.actionTarget.nodePath != searchInput.nodePath) {
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(addResultBtn.actionTarget)) {
                            productAttached = true
                            break
                        }
                    }
                }
                hadCleanSearchAttempt
            }

            if (outcome == null || (!productAttached && outcome == false)) {
                uiTimeoutCount++
            }

            if (productAttached) {
                attachedCount++
            } else {
                // Partial failure policy: log warning for skipped/OOS/non-affiliate product & continue
                runCatching {
                    repository.recordLocalLogOfflineFirst(
                        stepName = STEP_STATE_5_PRODUCT_SKIPPED,
                        status = "warning",
                        message = "Produk #${index + 1}/${products.size} '${product.productName.take(60)}' gagal disematkan " +
                            "(stok habis / non-affiliate / tidak ditemukan) untuk Video #$sequenceNumber — dilewati.",
                        queueItemId = queueId,
                    )
                }
            }
        }

        // Zero-product abort policy:
        // - If search UI/network timed out on any product and 0 attached -> TransientFailure (eligible for retry)
        // - If search UI loaded cleanly for all searchable products & 0/N attached -> ZeroProductsAborted (NO auto-retry!)
        if (attachedCount == 0) {
            return if (uiTimeoutCount > 0) {
                State5Outcome.Failure(
                    buildWatchdogFailure(
                        stepName = STEP_STATE_5_ATTACH_PRODUCTS,
                        reason = "Timeout jaringan/UI Shopee saat mencari produk ($uiTimeoutCount/${products.size} timeout) Video #$sequenceNumber.",
                    ),
                )
            } else {
                State5Outcome.Failure(
                    StateMachineExecutionResult.ZeroProductsAborted(
                        message = "0 dari ${products.size} produk berhasil disematkan pada Video #$sequenceNumber. " +
                            "Upload dibatalkan agar video tidak tayang tanpa keranjang affiliate — perbaiki tautan produk di Studio.",
                    ),
                )
            }
        }

        // At least 1 product attached -> confirm selection (Selesai / Simpan) and return to Post Details
        val confirmed = withTimeoutOrNull(timeouts.state5OpenPickerMs) {
            while (true) {
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }
                if (NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.FINAL_POST_BUTTON) != null &&
                    NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.PRODUCT_PICKER_DONE_BUTTON) == null
                ) {
                    return@withTimeoutOrNull true
                }
                val doneBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.PRODUCT_PICKER_DONE_BUTTON)
                if (doneBtn != null) {
                    humanDelayAndCheckCaptcha()
                    if (safeClickNode(doneBtn.actionTarget)) {
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        return@withTimeoutOrNull true
                    }
                }
                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        return if (confirmed == true) {
            State5Outcome.Attached(attachedCount)
        } else {
            State5Outcome.Failure(
                buildWatchdogFailure(
                    stepName = STEP_STATE_5_ATTACH_PRODUCTS,
                    reason = "Watchdog timeout saat menekan tombol Selesai setelah menyematkan $attachedCount produk.",
                ),
            )
        }
    }

    internal suspend fun runState6PrePostSafetyCheck(): StateMachineExecutionResult? {
        val completed = withTimeoutOrNull(timeouts.state6SafetyCheckMs) {
            while (true) {
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                val checkedSocialToggles = NodeFinder.findCheckedExternalSocialShareToggles(snapshot)
                if (checkedSocialToggles.isEmpty()) {
                    return@withTimeoutOrNull true
                }

                for (toggle in checkedSocialToggles) {
                    humanDelayAndCheckCaptcha()
                    safeClickNode(toggle)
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
                stepName = STEP_STATE_6_SAFETY_CHECK,
                reason = "Watchdog timeout (${timeouts.state6SafetyCheckMs / 1000}s): toggle berbagi media sosial eksternal masih aktif (ON) — upload dihentikan demi keamanan.",
            )
        }
    }

    internal suspend fun runState7PostAndVerify(
        itemWithProducts: QueueItemWithProducts,
        attachedProductsCount: Int,
        totalProductsCount: Int,
    ): StateMachineExecutionResult {
        val item = itemWithProducts.item

        val postedConfirmed = withTimeoutOrNull(timeouts.state7PostVerifyMs) {
            var tappedPost = false

            while (true) {
                yield()
                val snapshot = inspectSnapshotOrAbort()
                if (snapshot == null) {
                    bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                    continue
                }

                if (!tappedPost) {
                    val postBtn = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.FINAL_POST_BUTTON)
                    if (postBtn != null) {
                        humanDelayAndCheckCaptcha()
                        if (safeClickNode(postBtn.actionTarget)) {
                            tappedPost = true
                        }
                        bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
                        continue
                    }
                } else {
                    if (isUploadConfirmedOnScreen(snapshot)) {
                        return@withTimeoutOrNull true
                    }
                }

                bridge.awaitNextScreenUpdate(timeouts.pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

        if (postedConfirmed != true) {
            return buildWatchdogFailure(
                stepName = STEP_STATE_7_POST_AND_VERIFY,
                reason = "Watchdog timeout (${timeouts.state7PostVerifyMs / 1000}s) menunggu konfirmasi unggahan Video #${item.sequenceNumber} di Shopee.",
            )
        }

        // Upload verified! Commit 'completed', cancel alarm, cleanup MP4s, log & exit atomically
        // inside NonCancellable so a late [STOP] tap at the finish line cannot leave partial state.
        withContext(NonCancellable) {
            val postedAtUtc = CanonicalTimestamp.formatUtc(clockProvider())
            repository.updateQueueStatusOfflineFirst(
                queueId = item.id,
                newStatus = "completed",
                postedAtIso = postedAtUtc,
                errorMessage = null,
            )
            runCatching { exactAlarmScheduler?.cancelAlarm(item.id) }

            val settings = runCatching { deviceSettingsDao?.getSettings(item.targetDeviceId) }.getOrNull()
            val cleanupAfterPost = settings?.cleanupAfterPost ?: true
            runCatching {
                if (cleanupAfterPost) {
                    mediaStoreHelper.deletePublishedAndStagingFiles(
                        queueId = item.id,
                        localFilePath = item.localFilePath,
                        localThumbnailPath = item.localThumbnailPath,
                        deleteThumbnail = false,
                    )
                } else {
                    mediaStoreHelper.deletePublishedMediaOnly(item.id)
                }
            }

            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_STATE_7_COMPLETED,
                    status = "success",
                    message = "Video #${item.sequenceNumber} berhasil diposting ke Shopee Video " +
                        "($attachedProductsCount/$totalProductsCount produk tersemat).",
                    queueItemId = item.id,
                )
            }

            runCatching {
                preDownloadScheduler?.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = false,
                    reason = "upload_completed",
                )
            }

            runCatching { bridge.performHome() }
        }

        return StateMachineExecutionResult.Completed(
            attachedProductsCount = attachedProductsCount,
            totalProductsCount = totalProductsCount,
        )
    }

    private fun isUploadConfirmedOnScreen(snapshot: UiNodeSnapshot): Boolean {
        val visibleNodes = snapshot.flattenPreOrder().filter {
            !NodeFinder.isOwnOverlayNode(it) && it.isVisibleToUser
        }
        val hasSuccessText = visibleNodes.any { node ->
            val values = listOfNotNull(node.text, node.contentDescription)
            values.any { value ->
                ShopeeSelectorRegistry.UPLOAD_SUCCESS_INDICATORS.any { indicator ->
                    value.contains(indicator, ignoreCase = true)
                }
            }
        }
        if (hasSuccessText) return true

        // Alternative confirmation: transitioned cleanly away from Post Details back to Video feed/home
        val stillOnPostDetails = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.FINAL_POST_BUTTON) != null ||
            NodeFinder.findEditableInput(snapshot, ShopeeSelectorRegistry.CAPTION_INPUT_FIELD) != null
        val returnedToShopeeFeed = NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.HOME_VIDEO_TAB) != null ||
            NodeFinder.findFirst(snapshot, ShopeeSelectorRegistry.VIDEO_CREATE_BUTTON) != null

        return !stillOnPostDetails && returnedToShopeeFeed
    }

    private fun hasShopeeHomeViewContainer(snapshot: UiNodeSnapshot): Boolean =
        snapshot.flattenPreOrder().any { node ->
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            resId.endsWith(":id/home_view") || resId == "home_view" || resId.endsWith("/home_view")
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
        const val MAX_PRODUCTS_PER_VIDEO = 6
        private const val MAX_PROMO_POPUP_DISMISSALS = 5
        private const val MAX_PROMO_BACK_RECOVERIES = 2

        const val STEP_STATE_1_LAUNCH_SHOPEE = "STATE_1_LAUNCH_SHOPEE"
        const val STEP_STATE_2_PICK_GALLERY_VIDEO = "STATE_2_PICK_GALLERY_VIDEO"
        const val STEP_STATE_3_VIDEO_EDITOR = "STATE_3_VIDEO_EDITOR"
        const val STEP_STATE_4_INPUT_CAPTION = "STATE_4_INPUT_CAPTION"
        const val STEP_STATE_5_ATTACH_PRODUCTS = "STATE_5_ATTACH_PRODUCTS"
        const val STEP_STATE_5_PRODUCT_SKIPPED = "STATE_5_PRODUCT_SKIPPED"
        const val STEP_STATE_6_SAFETY_CHECK = "STATE_6_PRE_POST_SAFETY_CHECK"
        const val STEP_STATE_7_POST_AND_VERIFY = "STATE_7_POST_AND_VERIFY"
        const val STEP_STATE_7_COMPLETED = "STATE_7_COMPLETED"

        /**
         * Builds ordered product search queries per Docs/05 Section 5:
         * 1) `resolved_url` (or `shopee_url` if unresolved)
         * 2) Fallback: first 4–5 words of `product_name`
         */
        fun buildProductSearchQueries(product: ProductEntity): List<String> = buildList {
            val primaryUrl = product.resolvedUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: product.shopeeUrl.trim().takeIf { it.isNotEmpty() }
            if (primaryUrl != null) add(primaryUrl)

            val fallbackWords = product.productName
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .take(5)
                .joinToString(" ")
            if (fallbackWords.isNotEmpty() && !fallbackWords.equals(primaryUrl, ignoreCase = true)) {
                add(fallbackWords)
            }
        }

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
