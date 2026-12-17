package com.shofast.app.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.shofast.app.BuildConfig
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.domain.accessibility.Humanizer
import com.shofast.app.domain.accessibility.NodeBounds
import com.shofast.app.domain.accessibility.NodeFinder
import com.shofast.app.domain.accessibility.ShopeeSelectorRegistry
import com.shofast.app.domain.accessibility.UiNodeSnapshot
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

sealed interface DebugInspectorTriggerResult {
    data class CapturedImmediately(val byteSize: Int) : DebugInspectorTriggerResult
    data object ArmedForNextShopeeScreen : DebugInspectorTriggerResult
    data object ServiceNotConnected : DebugInspectorTriggerResult
    data object NotDebugBuild : DebugInspectorTriggerResult
}

/**
 * ShoFast Accessibility Service strictly scoped to `com.shopee.id` via
 * `res/xml/accessibility_service_config.xml`.
 *
 * Micro-Step 7.2 provides:
 * - Service lifecycle & connection tracking (`isConnectedFlow`).
 * - Window snapshot extraction (`UiNodeSnapshot`) + safe action primitives (`ACTION_CLICK`,
 *   `Humanizer.tapBoundsWithJitter`, `ACTION_SET_TEXT` with S10-safe sensitive clipboard fallback).
 * - Dual `BuildConfig.DEBUG`-gated Live Shopee Node Inspector triggers (both `adb` broadcast and
 *   in-app debug button inside `PermissionCheckerDialog`) saving PII-redacted `<= 4 KB` dumps to
 *   Room `automation_logs` without requiring a USB cable.
 */
@AndroidEntryPoint
class ShoFastAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var repository: ShoFastRepository

    @Inject
    lateinit var humanizer: Humanizer

    internal var repositoryOverride: ShoFastRepository? = null
    internal var rootSnapshotProviderOverride: (() -> UiNodeSnapshot?)? = null
    internal var isDebugBuildOverride: Boolean? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingInspectorCapture = AtomicBoolean(false)
    private var debugInspectorReceiver: BroadcastReceiver? = null
    internal var lastInspectorPersistJob: Job? = null
    internal var lastInspectorError: Throwable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef.set(this)
        connectedFlowInternal.value = true
        registerDebugInspectorReceiverIfDebug()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty() && pkg != ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) return

        windowEventsInternal.tryEmit(Unit)

        // Optional global event listener (used by Phase 7.5 Captcha/Login instant detector)
        activeEventListenerRef.get()?.let { listener ->
            captureCurrentShopeeSnapshot()?.let { snapshot ->
                listener.invoke(snapshot)
            }
        }

        // One-shot DEBUG-only Live Node Inspector trigger (captures next Shopee screen automatically)
        if (isDebugEnabled() && pendingInspectorCapture.compareAndSet(true, false)) {
            captureAndPersistRedactedNodeDump(source = "shopee_window_event")
        }
    }

    override fun onInterrupt() {
        // Keep service resilient; active state machine observes cancellation/timeouts independently
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownInstance()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun teardownInstance() {
        unregisterDebugInspectorReceiverSafely()
        if (instanceRef.get() === this) {
            instanceRef.set(null)
        }
        connectedFlowInternal.value = false
        pendingInspectorCapture.set(false)
        windowEventsInternal.tryEmit(Unit)
    }

    private fun isDebugEnabled(): Boolean = isDebugBuildOverride ?: BuildConfig.DEBUG

    private fun resolveRepository(): ShoFastRepository? =
        repositoryOverride ?: if (::repository.isInitialized) repository else null

    private fun resolveHumanizer(): Humanizer =
        if (::humanizer.isInitialized) humanizer else Humanizer()

    /**
     * Captures an immutable [UiNodeSnapshot] of the currently visible `com.shopee.id` window,
     * falling back to scanning interactive windows if an overlay sits above Shopee.
     */
    fun captureCurrentShopeeSnapshot(): UiNodeSnapshot? {
        rootSnapshotProviderOverride?.let { return it.invoke() }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null && activeRoot.packageName?.toString() == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) {
            return UiNodeSnapshot.fromAccessibilityNodeInfo(activeRoot)
        }

        // When ShoFast Mini HUD is visible, scan interactive windows for Shopee's root window
        val shopeeWindowRoot = runCatching { windows }.getOrNull()
            ?.asSequence()
            ?.mapNotNull { runCatching { it.root }.getOrNull() }
            ?.firstOrNull { it.packageName?.toString() == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME }
        if (shopeeWindowRoot != null) {
            return UiNodeSnapshot.fromAccessibilityNodeInfo(shopeeWindowRoot)
        }

        return UiNodeSnapshot.fromAccessibilityNodeInfo(activeRoot)
    }

    private fun resolveLiveShopeeRoot(): AccessibilityNodeInfo? {
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null && activeRoot.packageName?.toString() == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) {
            return activeRoot
        }
        return runCatching { windows }.getOrNull()
            ?.asSequence()
            ?.mapNotNull { runCatching { it.root }.getOrNull() }
            ?.firstOrNull { it.packageName?.toString() == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME }
            ?: activeRoot
    }

    /**
     * Clicks a matched node preferring `ACTION_CLICK` when clickable, and falling back to
     * `Humanizer.tapBoundsWithJitter()` (`±12px`, `65–120ms` stroke) for custom canvas/Compose views.
     */
    suspend fun clickSnapshotNode(node: UiNodeSnapshot): Boolean {
        val liveRoot = resolveLiveShopeeRoot()
        val liveNode = UiNodeSnapshot.resolveLiveNodeByPath(liveRoot, node.nodePath)
        if (liveNode != null && liveNode.isClickable && liveNode.isEnabled) {
            val clicked = runCatching { liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                .getOrDefault(false)
            if (clicked) return true
        }
        return tapBoundsWithJitter(node.bounds)
    }

    suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean =
        resolveHumanizer().tapBoundsWithJitter(this, bounds)

    /**
     * Sets text on an editable node prioritizing `ACTION_SET_TEXT` (Security Audit S10: avoids
     * Android 13+ clipboard paste overlay). Falls back to sensitive-flagged clipboard paste +
     * immediate clipboard clear inside `finally` ONLY if `ACTION_SET_TEXT` is rejected.
     */
    suspend fun setTextOnSnapshotNode(node: UiNodeSnapshot, text: String): Boolean {
        val liveRoot = resolveLiveShopeeRoot()
        val liveNode = UiNodeSnapshot.resolveLiveNodeByPath(liveRoot, node.nodePath) ?: return false

        runCatching { liveNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setDirectly = runCatching {
            liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (setDirectly) return true

        // Protected S10 fallback: mark EXTRA_IS_SENSITIVE on API 33+ and wipe clipboard in finally
        return pasteViaSensitiveClipboardFallback(liveNode, text)
    }

    private fun pasteViaSensitiveClipboardFallback(
        liveNode: AccessibilityNodeInfo,
        text: String,
    ): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText("shofast_caption", text).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        return try {
            // Select existing text first so ACTION_PASTE replaces previous query cleanly instead of appending
            val existingLen = liveNode.text?.length ?: 0
            if (existingLen > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                }
                runCatching { liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
            }
            clipboard.setPrimaryClip(clip)
            runCatching { liveNode.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
                .getOrDefault(false)
        } finally {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    clipboard.clearPrimaryClip()
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }
    }

    internal fun triggerDebugNodeInspector(source: String): DebugInspectorTriggerResult {
        if (!isDebugEnabled()) {
            return DebugInspectorTriggerResult.NotDebugBuild
        }
        val snapshot = captureCurrentShopeeSnapshot()
        return if (snapshot != null && snapshot.packageName == ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME) {
            val dump = NodeFinder.dumpRedactedNodeTree(snapshot)
            persistInspectorDumpAsync(dump, source)
            DebugInspectorTriggerResult.CapturedImmediately(
                byteSize = dump.toByteArray(Charsets.UTF_8).size,
            )
        } else {
            pendingInspectorCapture.set(true)
            DebugInspectorTriggerResult.ArmedForNextShopeeScreen
        }
    }

    private fun captureAndPersistRedactedNodeDump(source: String) {
        val snapshot = captureCurrentShopeeSnapshot()
        val dump = NodeFinder.dumpRedactedNodeTree(snapshot)
        persistInspectorDumpAsync(dump, source)
    }

    private fun persistInspectorDumpAsync(redactedDump: String, source: String) {
        val repo = resolveRepository() ?: return
        val bytes = redactedDump.toByteArray(Charsets.UTF_8).size
        lastInspectorError = null
        lastInspectorPersistJob = serviceScope.launch {
            runCatching {
                repo.recordLocalLogOfflineFirst(
                    stepName = STEP_LIVE_NODE_INSPECTOR,
                    status = "info",
                    message = "Live Shopee Node Inspector ($source) menangkap hierarki UI ter-redaksi ($bytes B).",
                    debugNodeDump = redactedDump,
                )
            }.onFailure { err ->
                lastInspectorError = err
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerDebugInspectorReceiverIfDebug() {
        if (!isDebugEnabled() || debugInspectorReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_DEBUG_INSPECT_NODES) {
                    triggerDebugNodeInspector(source = "adb_broadcast")
                }
            }
        }
        val filter = IntentFilter(ACTION_DEBUG_INSPECT_NODES)
        // Strictly gated behind BuildConfig.DEBUG so adb shell can trigger Live Node Inspector
        // during local A53/A54 calibration; release builds NEVER register this receiver.
        ContextCompat.registerReceiver(
            this,
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        debugInspectorReceiver = receiver
    }

    private fun unregisterDebugInspectorReceiverSafely() {
        val receiver = debugInspectorReceiver ?: return
        debugInspectorReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    companion object {
        const val ACTION_DEBUG_INSPECT_NODES = "com.shofast.app.debug.INSPECT_SHOPEE_NODES"
        const val STEP_LIVE_NODE_INSPECTOR = "LIVE_NODE_INSPECTOR"

        private val instanceRef = AtomicReference<ShoFastAccessibilityService?>(null)
        private val connectedFlowInternal = MutableStateFlow(false)
        private val windowEventsInternal = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        private val activeEventListenerRef = AtomicReference<((UiNodeSnapshot) -> Unit)?>(null)

        val isConnectedFlow: StateFlow<Boolean> = connectedFlowInternal.asStateFlow()
        val windowChangeEvents: SharedFlow<Unit> = windowEventsInternal.asSharedFlow()

        fun currentInstance(): ShoFastAccessibilityService? = instanceRef.get()

        fun isConnected(): Boolean = instanceRef.get() != null

        fun setActiveEventListener(listener: ((UiNodeSnapshot) -> Unit)?) {
            activeEventListenerRef.set(listener)
        }

        /**
         * In-app DEBUG-only Live Node Inspector trigger (invoked from `PermissionCheckerDialog`
         * so A53/A54 field calibration works without a USB cable).
         */
        fun triggerDebugInspectorFromUi(): DebugInspectorTriggerResult {
            if (!BuildConfig.DEBUG) return DebugInspectorTriggerResult.NotDebugBuild
            val service = instanceRef.get() ?: return DebugInspectorTriggerResult.ServiceNotConnected
            return service.triggerDebugNodeInspector(source = "permission_dialog_debug_btn")
        }

        internal fun resetForTest() {
            instanceRef.set(null)
            connectedFlowInternal.value = false
            activeEventListenerRef.set(null)
        }
    }
}
