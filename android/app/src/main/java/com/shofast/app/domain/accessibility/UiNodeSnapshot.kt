package com.shofast.app.domain.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class NodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + (width / 2)
    val centerY: Int get() = top + (height / 2)
    val isValidForTap: Boolean get() = width > 0 && height > 0 && right > 0 && bottom > 0
}

/**
 * Immutable, pure-Kotlin snapshot of an Android [AccessibilityNodeInfo] tree.
 *
 * Enables:
 * 1. Zero-memory-leak node traversal (live [AccessibilityNodeInfo] trees are converted quickly
 *    without holding stale IPC proxies across coroutine suspension points).
 * 2. Deterministic synthetic Shopee UI node-tree unit tests for `STATE_1..7`, `NodeFinder`,
 *    PII redaction, and Captcha/Login detection.
 */
data class UiNodeSnapshot(
    val nodePath: String = "0",
    val packageName: String = ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME,
    val className: String = "",
    val viewIdResourceName: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val bounds: NodeBounds = NodeBounds(0, 0, 100, 100),
    val isClickable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEditable: Boolean = false,
    val isEnabled: Boolean = true,
    val isVisibleToUser: Boolean = true,
    val isFocused: Boolean = false,
    val isPassword: Boolean = false,
    val children: List<UiNodeSnapshot> = emptyList(),
) {
    val isEditTextLike: Boolean
        get() = isEditable || className.endsWith("EditText", ignoreCase = true)

    val isToggleLike: Boolean
        get() = isCheckable ||
            className.endsWith("Switch", ignoreCase = true) ||
            className.endsWith("SwitchCompat", ignoreCase = true) ||
            className.endsWith("CheckBox", ignoreCase = true) ||
            className.endsWith("ToggleButton", ignoreCase = true)

    fun flattenPreOrder(): List<UiNodeSnapshot> {
        val out = ArrayList<UiNodeSnapshot>(32)
        fun visit(node: UiNodeSnapshot) {
            out.add(node)
            for (child in node.children) {
                visit(child)
            }
        }
        visit(this)
        return out
    }

    companion object {
        private const val MAX_TREE_DEPTH = 32
        private const val MAX_TOTAL_NODES = 600

        fun fromAccessibilityNodeInfo(root: AccessibilityNodeInfo?): UiNodeSnapshot? {
            if (root == null) return null
            var visited = 0

            fun build(node: AccessibilityNodeInfo, path: String, depth: Int): UiNodeSnapshot? {
                if (depth > MAX_TREE_DEPTH || visited >= MAX_TOTAL_NODES) return null
                visited++

                val rect = Rect()
                node.getBoundsInScreen(rect)
                val childSnapshots = ArrayList<UiNodeSnapshot>()
                val childCount = node.childCount.coerceAtLeast(0)
                for (i in 0 until childCount) {
                    if (visited >= MAX_TOTAL_NODES) break
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    val builtChild = build(child, "$path.$i", depth + 1)
                    if (builtChild != null) {
                        childSnapshots.add(builtChild)
                    }
                }

                return UiNodeSnapshot(
                    nodePath = path,
                    packageName = node.packageName?.toString().orEmpty(),
                    className = node.className?.toString().orEmpty(),
                    viewIdResourceName = node.viewIdResourceName,
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    hintText = node.hintText?.toString(),
                    bounds = NodeBounds(rect.left, rect.top, rect.right, rect.bottom),
                    isClickable = node.isClickable,
                    isCheckable = node.isCheckable,
                    isChecked = node.isChecked,
                    isEditable = node.isEditable,
                    isEnabled = node.isEnabled,
                    isVisibleToUser = node.isVisibleToUser,
                    isFocused = node.isFocused,
                    isPassword = node.isPassword,
                    children = childSnapshots,
                )
            }

            return build(root, "0", 0)
        }

        /**
         * Resolves a live [AccessibilityNodeInfo] matching a previously captured [nodePath]
         * (`"0.2.1"` -> root -> child 2 -> child 1) right before dispatching an action.
         */
        fun resolveLiveNodeByPath(
            root: AccessibilityNodeInfo?,
            nodePath: String,
        ): AccessibilityNodeInfo? {
            if (root == null || nodePath.isBlank()) return null
            val parts = nodePath.split('.')
            if (parts.firstOrNull() != "0") return null
            var current: AccessibilityNodeInfo = root
            for (i in 1 until parts.size) {
                val idx = parts[i].toIntOrNull() ?: return null
                if (idx < 0 || idx >= current.childCount) return null
                val next = runCatching { current.getChild(idx) }.getOrNull() ?: return null
                current = next
            }
            return current
        }
    }
}
