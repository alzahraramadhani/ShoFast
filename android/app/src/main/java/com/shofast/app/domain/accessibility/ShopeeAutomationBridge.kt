package com.shofast.app.domain.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import com.shofast.app.service.ShoFastAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Platform bridge between [AutopilotStateMachine] and [ShoFastAccessibilityService] / Android
 * PackageManager so `STATE_1..7` executes identically on physical Samsung A53/A54 devices and
 * against synthetic Shopee node-tree simulators in JVM unit tests.
 */
interface ShopeeAutomationBridge {
    fun isServiceConnected(): Boolean
    fun launchShopeeApp(): Boolean
    fun getCurrentSnapshot(): UiNodeSnapshot?
    suspend fun clickNode(node: UiNodeSnapshot): Boolean
    suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean
    suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean
    fun performBack(): Boolean
    fun performHome(): Boolean
    suspend fun awaitNextScreenUpdate(timeoutMs: Long = 600L)
}

@Singleton
class AndroidShopeeAutomationBridge @Inject constructor(
    @ApplicationContext private val context: Context,
) : ShopeeAutomationBridge {

    override fun isServiceConnected(): Boolean = ShoFastAccessibilityService.isConnected()

    override fun launchShopeeApp(): Boolean {
        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME)
            ?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            ?: return false

        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    override fun getCurrentSnapshot(): UiNodeSnapshot? =
        ShoFastAccessibilityService.currentInstance()?.captureCurrentShopeeSnapshot()

    override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
        val service = ShoFastAccessibilityService.currentInstance() ?: return false
        return service.clickSnapshotNode(node)
    }

    override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean {
        val service = ShoFastAccessibilityService.currentInstance() ?: return false
        return service.tapBoundsWithJitter(bounds)
    }

    override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean {
        val service = ShoFastAccessibilityService.currentInstance() ?: return false
        return service.setTextOnSnapshotNode(node, text)
    }

    override fun performBack(): Boolean {
        val service = ShoFastAccessibilityService.currentInstance() ?: return false
        return runCatching {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }.getOrDefault(false)
    }

    override fun performHome(): Boolean {
        val service = ShoFastAccessibilityService.currentInstance() ?: return false
        return runCatching {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.getOrDefault(false)
    }

    override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs.coerceAtLeast(50L)) {
            ShoFastAccessibilityService.windowChangeEvents.first()
        }
    }
}
