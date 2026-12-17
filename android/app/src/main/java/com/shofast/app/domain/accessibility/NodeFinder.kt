package com.shofast.app.domain.accessibility

import com.shofast.app.data.security.LogRedactor
import kotlin.math.abs

/**
 * Multi-Strategy Node Finder & PII-Redacted Node Tree Dumper (Docs/05 Section 5 & Section 7):
 *
 * - Always ignores ShoFast's own overlay package (`com.shofast.app`) to guarantee zero HUD self-tap.
 * - Priority 1: Indonesian (primary) + English (fallback) text / content-description match.
 * - Priority 2: ViewId / ResourceName match.
 * - Priority 3: ClassName + hierarchy / position (e.g., first editable `EditText`, top-left gallery
 *   video tile, checked social-share `Switch`/`CheckBox`).
 * - Redacted node tree dumper enforces PII scrubbing (`Rp`, phones, emails, tokens, `>= 6 digits`,
 *   password nodes) and a strict `<= 4096 bytes` UTF-8 size limit.
 */
object NodeFinder {

    const val MAX_NODE_DUMP_UTF8_BYTES = 4096
    private const val SHOFAST_PACKAGE_NAME = "com.shofast.app"

    data class MatchedNode(
        val matchedNode: UiNodeSnapshot,
        val actionTarget: UiNodeSnapshot,
    )

    /**
     * Finds the best visible non-ShoFast node matching [spec] using the 3-tier priority order:
     * 1) Text / ContentDescription exact match, then contains match
     * 2) ViewId resource name match
     * 3) ClassName fallback (when `allowClassNameFallback` is enabled)
     *
     * Resolves `actionTarget` to the matched node itself if clickable/editable, or the nearest
     * clickable ancestor so container taps work reliably in Shopee Video.
     */
    fun findFirst(
        root: UiNodeSnapshot,
        spec: NodeSelectorSpec,
        requireVisible: Boolean = true,
    ): MatchedNode? {
        val parentMap = buildParentMap(root)
        val candidates = root.flattenPreOrder().filter { node ->
            !isOwnOverlayNode(node) &&
                (!requireVisible || node.isVisibleToUser) &&
                node.isEnabled &&
                !isBlockedCommissionNode(node) &&
                (!spec.excludeChecked || !(node.isCheckable && node.isChecked)) &&
                !matchesExcludedText(node, spec.excludeTextSubstrings)
        }

        fun toValidMatch(node: UiNodeSnapshot): MatchedNode? {
            val target = resolveActionTarget(node, parentMap, spec.preferEditable)
            if (spec.requireClickableTarget && !target.isClickable) return null
            if (spec.excludeChecked && target.isCheckable && target.isChecked) return null
            return MatchedNode(node, target)
        }

        // Priority 1a: Exact case-insensitive text or contentDescription match
        if (spec.textOrDescCandidates.isNotEmpty()) {
            val exactMatch = candidates.firstNotNullOfOrNull { node ->
                if (matchesAnyTextOrDesc(node, spec.textOrDescCandidates, exactOnly = true, maxTextLength = spec.maxTextLength)) {
                    toValidMatch(node)
                } else {
                    null
                }
            }
            if (exactMatch != null) return exactMatch

            // Priority 1b: Word-boundary contains match (disabled when exactTextMatchOnly = true;
            // never matches single-char/symbol tokens like "+" or "×" inside unrelated labels)
            if (!spec.exactTextMatchOnly) {
                val containsMatch = candidates.firstNotNullOfOrNull { node ->
                    if (matchesAnyTextOrDesc(node, spec.textOrDescCandidates, exactOnly = false, maxTextLength = spec.maxTextLength)) {
                        toValidMatch(node)
                    } else {
                        null
                    }
                }
                if (containsMatch != null) return containsMatch
            }
        }

        // Priority 2: ViewId resource name suffix/contains match
        if (spec.viewIdHints.isNotEmpty()) {
            val idMatch = candidates.firstNotNullOfOrNull { node ->
                val resId = node.viewIdResourceName?.lowercase().orEmpty()
                if (resId.isNotEmpty() && spec.viewIdHints.any { hint ->
                        resId.endsWith("/$hint") || resId.contains(hint, ignoreCase = true)
                    }
                ) {
                    toValidMatch(node)
                } else {
                    null
                }
            }
            if (idMatch != null) return idMatch
        }

        // Priority 3: ClassName / editable fallback
        if (spec.classNameHints.isNotEmpty()) {
            val classMatch = candidates.firstNotNullOfOrNull { node ->
                val matchesClass = spec.classNameHints.any { hint ->
                    node.className.endsWith(hint, ignoreCase = true) ||
                        node.className.equals(hint, ignoreCase = true)
                }
                val matchesEditable = !spec.preferEditable || node.isEditTextLike
                if (matchesClass && matchesEditable) toValidMatch(node) else null
            }
            if (classMatch != null) return classMatch
        }

        return null
    }

    /**
     * Finds the first editable input (`EditText`) matching optional hint/id cues, falling back
     * to the first visible enabled `EditText` in the screen hierarchy.
     */
    fun findEditableInput(
        root: UiNodeSnapshot,
        spec: NodeSelectorSpec,
    ): UiNodeSnapshot? {
        val candidates = root.flattenPreOrder().filter { node ->
            !isOwnOverlayNode(node) && node.isVisibleToUser && node.isEnabled && node.isEditTextLike
        }
        if (candidates.isEmpty()) return null

        // Prefer matching hint/text/contentDescription
        if (spec.textOrDescCandidates.isNotEmpty()) {
            val hinted = candidates.firstOrNull { node ->
                val combined = listOfNotNull(node.hintText, node.text, node.contentDescription)
                combined.any { value ->
                    spec.textOrDescCandidates.any { needle -> value.contains(needle, ignoreCase = true) }
                }
            }
            if (hinted != null) return hinted
        }

        // Prefer matching viewId
        if (spec.viewIdHints.isNotEmpty()) {
            val idMatched = candidates.firstOrNull { node ->
                val resId = node.viewIdResourceName?.lowercase().orEmpty()
                resId.isNotEmpty() && spec.viewIdHints.any { resId.contains(it, ignoreCase = true) }
            }
            if (idMatched != null) return idMatched
        }

        return candidates.firstOrNull()
    }

    /**
     * Structurally detects unlabeled/icon-only floating Shopee ad/promo popup close (`X`) buttons
     * calibrated from live Samsung A53 `com.shopee.id` dumps:
     * - A centered floating ad banner (`45–95%` screen width, `18–78%` screen height)
     * - Paired with a sibling compact square close icon (`ImageView`/`ViewGroup`) positioned
     *   either directly below-center of the banner or at its top-right corner.
     *
     * Never climbs to full-screen clickable containers or taps the banner itself.
     */
    fun findVisualPromoPopupCloseButton(root: UiNodeSnapshot): UiNodeSnapshot? {
        val screenW = root.bounds.width.takeIf { it > 0 } ?: 1080
        val screenH = root.bounds.height.takeIf { it > 0 } ?: 2400
        val parentMap = buildParentMap(root)

        val minBannerW = (screenW * 0.45f).toInt()
        val maxBannerW = (screenW * 0.95f).toInt()
        val minBannerH = (screenH * 0.18f).toInt()
        val maxBannerH = (screenH * 0.78f).toInt()
        val centerToleranceX = (screenW * 0.12f).toInt()

        val minIconSize = (screenW * 0.03f).toInt().coerceAtLeast(24)
        val maxIconSize = (screenW * 0.16f).toInt()
        val maxClickableAncestorSize = (screenW * 0.20f).toInt()
        val maxBelowGap = (screenH * 0.20f).toInt()

        val containers = root.flattenPreOrder().filter { node ->
            !isOwnOverlayNode(node) && node.isVisibleToUser && node.isEnabled
        }

        for (container in containers) {
            val visibleChildren = container.children.filter {
                !isOwnOverlayNode(it) && it.isVisibleToUser && it.isEnabled
            }
            if (visibleChildren.size < 2) continue

            val banner = visibleChildren.firstOrNull { child ->
                val bw = child.bounds.width
                val bh = child.bounds.height
                val centered = abs(child.bounds.centerX - (screenW / 2)) <= centerToleranceX
                if (bw !in minBannerW..maxBannerW || bh !in minBannerH..maxBannerH || !centered) {
                    return@firstOrNull false
                }
                if (isBlockedCommissionNode(child)) return@firstOrNull false
                val subtree = child.flattenPreOrder()
                val hasEdit = subtree.any { it.isEditTextLike && it.isVisibleToUser }
                val hasVisualMedia = subtree.any {
                    it.isVisibleToUser && (
                        it.className.contains("ImageView", ignoreCase = true) ||
                            it.className.contains("ViewGroup", ignoreCase = true)
                        )
                }
                !hasEdit && hasVisualMedia
            } ?: continue

            val siblingNodes = visibleChildren
                .filter { it.nodePath != banner.nodePath }
                .flatMap { it.flattenPreOrder() }
                .filter { node ->
                    !isOwnOverlayNode(node) &&
                        node.isVisibleToUser &&
                        node.isEnabled &&
                        !node.isEditTextLike &&
                        !node.isToggleLike &&
                        !isBlockedCommissionNode(node)
                }

            val closeCandidate = siblingNodes.firstOrNull { icon ->
                val classOk = icon.className.contains("ImageView", ignoreCase = true) ||
                    icon.className.contains("ImageButton", ignoreCase = true) ||
                    icon.className.contains("ViewGroup", ignoreCase = true) ||
                    (icon.text?.trim()?.length ?: 0) <= 2
                if (!classOk) return@firstOrNull false
                if ((icon.text?.trim()?.length ?: 0) > 6) return@firstOrNull false

                val iw = icon.bounds.width
                val ih = icon.bounds.height
                if (iw !in minIconSize..maxIconSize || ih !in minIconSize..maxIconSize) {
                    return@firstOrNull false
                }
                val aspect = iw.toFloat() / ih.toFloat()
                if (aspect !in 0.65f..1.55f) return@firstOrNull false

                val belowCenter = abs(icon.bounds.centerX - banner.bounds.centerX) <= centerToleranceX &&
                    icon.bounds.top >= banner.bounds.bottom - 24 &&
                    icon.bounds.top <= banner.bounds.bottom + maxBelowGap

                val topRightMinX = banner.bounds.right - (screenW * 0.16f).toInt()
                val topRightMaxX = banner.bounds.right + (screenW * 0.12f).toInt()
                val topRightMinY = banner.bounds.top - (screenH * 0.12f).toInt()
                val topRightMaxY = banner.bounds.top + (screenH * 0.16f).toInt()
                val topRight = icon.bounds.centerX in topRightMinX..topRightMaxX &&
                    icon.bounds.centerY in topRightMinY..topRightMaxY

                belowCenter || topRight
            }

            if (closeCandidate != null) {
                if (closeCandidate.isClickable) return closeCandidate
                var cursor = parentMap[closeCandidate.nodePath]
                var hops = 0
                while (cursor != null && hops < 2) {
                    if (cursor.isClickable &&
                        !isOwnOverlayNode(cursor) &&
                        cursor.bounds.width <= maxClickableAncestorSize &&
                        cursor.bounds.height <= maxClickableAncestorSize
                    ) {
                        return cursor
                    }
                    cursor = parentMap[cursor.nodePath]
                    hops++
                }
                return closeCandidate
            }
        }
        return null
    }

    /**
     * Finds the top-left (index 0) video tile in Shopee Video's Gallery grid (STATE_2).
     * Prefers clickable media/grid children inside RecyclerView/GridView, sorted by `top`, then `left`.
     */
    fun findTopLeftGalleryVideoItem(root: UiNodeSnapshot): UiNodeSnapshot? {
        val parentMap = buildParentMap(root)
        val allNodes = root.flattenPreOrder().filter { !isOwnOverlayNode(it) && it.isVisibleToUser && it.isEnabled }

        // Strategy A: Direct children of a RecyclerView/GridView with valid tile dimensions
        val gridContainers = allNodes.filter { node ->
            node.className.contains("RecyclerView", ignoreCase = true) ||
                node.className.contains("GridView", ignoreCase = true) ||
                node.viewIdResourceName?.contains("gallery", ignoreCase = true) == true ||
                node.viewIdResourceName?.contains("media_grid", ignoreCase = true) == true
        }
        val gridTiles = gridContainers
            .flatMap { it.children }
            .filter { child ->
                child.isVisibleToUser &&
                    child.isEnabled &&
                    child.bounds.width >= 60 &&
                    child.bounds.height >= 60 &&
                    !isHeaderOrTabText(child)
            }
            .sortedWith(compareBy<UiNodeSnapshot> { it.bounds.top }.thenBy { it.bounds.left })

        if (gridTiles.isNotEmpty()) {
            return resolveActionTarget(gridTiles.first(), parentMap, preferEditable = false)
        }

        // Strategy B: Fallback to viewId hints for gallery/video thumbnail items
        val hintedTiles = allNodes
            .filter { node ->
                val id = node.viewIdResourceName?.lowercase().orEmpty()
                val desc = node.contentDescription?.lowercase().orEmpty()
                (
                    id.contains("video_item") ||
                        id.contains("gallery_item") ||
                        id.contains("media_thumb") ||
                        desc.contains("video")
                    ) &&
                    node.bounds.width >= 60 &&
                    node.bounds.height >= 60 &&
                    !isHeaderOrTabText(node)
            }
            .sortedWith(compareBy<UiNodeSnapshot> { it.bounds.top }.thenBy { it.bounds.left })

        return hintedTiles.firstOrNull()?.let { resolveActionTarget(it, parentMap, preferEditable = false) }
    }

    /**
     * Finds all visible social-share toggles (`WhatsApp`, `Instagram`, `Facebook`, `TikTok`, etc.)
     * in STATE_6 along with their current `isChecked` state so any `true` switch can be forced `OFF`.
     */
    fun findCheckedExternalSocialShareToggles(
        root: UiNodeSnapshot,
        socialKeywords: List<String> = ShopeeSelectorRegistry.EXTERNAL_SOCIAL_SHARE_KEYWORDS,
    ): List<UiNodeSnapshot> {
        val parentMap = buildParentMap(root)
        val results = LinkedHashSet<UiNodeSnapshot>()

        val allNodes = root.flattenPreOrder().filter {
            !isOwnOverlayNode(it) && it.isVisibleToUser && it.isEnabled
        }

        for (node in allNodes) {
            if (!node.isToggleLike || !node.isChecked) continue

            // Check the toggle itself first
            if (matchesAnyTextOrDesc(node, socialKeywords, exactOnly = false)) {
                results.add(node)
                continue
            }

            // Check sibling labels inside the same row container (parent / grandparent)
            val rowParent = parentMap[node.nodePath]
            val rowHasSocialKeyword = rowParent != null && rowParent.flattenPreOrder().any { sibling ->
                matchesAnyTextOrDesc(sibling, socialKeywords, exactOnly = false)
            }
            if (rowHasSocialKeyword) {
                results.add(node)
            }
        }

        return results.toList()
    }

    /**
     * Dumps a compact, PII-redacted tree summary strictly capped at `<= maxUtf8Bytes` (default 4 KB)
     * for Live Node Inspector & failure diagnostics (`Docs/05` Section 7, Security Audit S6).
     */
    fun dumpRedactedNodeTree(
        root: UiNodeSnapshot?,
        maxUtf8Bytes: Int = MAX_NODE_DUMP_UTF8_BYTES,
    ): String {
        if (root == null) return "[EMPTY_WINDOW]"

        val sb = StringBuilder(1024)
        fun visit(node: UiNodeSnapshot, depth: Int) {
            if (isOwnOverlayNode(node)) return
            if (sb.length > maxUtf8Bytes * 2) return // Fast stop before final UTF-8 truncation

            val indent = "  ".repeat(depth.coerceAtMost(12))
            val shortClass = node.className.substringAfterLast('.').ifEmpty { "Node" }
            val resId = node.viewIdResourceName?.substringAfter(":id/")
            val safeText = when {
                node.isPassword -> "[REDACTED_PASSWORD]"
                !node.text.isNullOrBlank() -> node.text.replace('\n', ' ').trim()
                else -> null
            }
            val safeDesc = if (node.isPassword) {
                null
            } else {
                node.contentDescription?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
            }
            val safeHint = node.hintText?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }

            val flags = buildList {
                if (node.isClickable) add("click")
                if (node.isEditable) add("edit")
                if (node.isCheckable) add(if (node.isChecked) "checked=true" else "checked=false")
                if (!node.isEnabled) add("disabled")
                if (!node.isVisibleToUser) add("hidden")
            }

            sb.append(indent)
                .append('[')
                .append(node.nodePath)
                .append("] ")
                .append(shortClass)
            if (!resId.isNullOrBlank()) {
                sb.append(" id=").append(resId)
            }
            if (safeText != null) {
                sb.append(" txt=\"").append(safeText).append('"')
            }
            if (safeDesc != null) {
                sb.append(" desc=\"").append(safeDesc).append('"')
            }
            if (safeHint != null) {
                sb.append(" hint=\"").append(safeHint).append('"')
            }
            sb.append(" b=[")
                .append(node.bounds.left).append(',')
                .append(node.bounds.top).append(',')
                .append(node.bounds.right).append(',')
                .append(node.bounds.bottom).append(']')
            if (flags.isNotEmpty()) {
                sb.append(' ').append(flags.joinToString(","))
            }
            sb.append('\n')

            for (child in node.children) {
                visit(child, depth + 1)
            }
        }

        visit(root, 0)
        return LogRedactor.redactNodeDump(sb.toString().trimEnd(), maxUtf8Bytes = maxUtf8Bytes)
    }

    internal fun isOwnOverlayNode(node: UiNodeSnapshot): Boolean =
        node.packageName.equals(SHOFAST_PACKAGE_NAME, ignoreCase = true)

    /**
     * Anti-Bot Rule #2 (`AGENTS.md`): never match or click Affiliate Commission Report UI nodes.
     */
    internal fun isBlockedCommissionNode(node: UiNodeSnapshot): Boolean {
        val texts = listOfNotNull(node.text, node.contentDescription)
        return texts.any { raw ->
            ShopeeSelectorRegistry.FORBIDDEN_COMMISSION_UI_TERMS.any { forbidden ->
                raw.contains(forbidden, ignoreCase = true)
            }
        }
    }

    private fun isHeaderOrTabText(node: UiNodeSnapshot): Boolean {
        val label = (node.text ?: node.contentDescription).orEmpty().trim()
        return label.equals("Video", ignoreCase = true) ||
            label.equals("Foto", ignoreCase = true) ||
            label.equals("Semua", ignoreCase = true) ||
            label.equals("Galeri", ignoreCase = true)
    }

    private fun matchesExcludedText(
        node: UiNodeSnapshot,
        excludedSubstrings: List<String>,
    ): Boolean {
        if (excludedSubstrings.isEmpty()) return false
        val values = listOfNotNull(
            node.text?.trim()?.takeIf { it.isNotEmpty() },
            node.contentDescription?.trim()?.takeIf { it.isNotEmpty() },
        )
        if (values.isEmpty()) return false
        return values.any { value ->
            excludedSubstrings.any { blocked -> value.contains(blocked, ignoreCase = true) }
        }
    }

    private fun matchesAnyTextOrDesc(
        node: UiNodeSnapshot,
        needles: List<String>,
        exactOnly: Boolean,
        maxTextLength: Int = Int.MAX_VALUE,
    ): Boolean {
        val values = listOfNotNull(
            node.text?.trim()?.takeIf { it.isNotEmpty() && it.length <= maxTextLength },
            node.contentDescription?.trim()?.takeIf { it.isNotEmpty() && it.length <= maxTextLength },
        )
        if (values.isEmpty()) return false
        return values.any { value ->
            needles.any { needle ->
                val trimmedNeedle = needle.trim()
                if (trimmedNeedle.isEmpty()) return@any false
                if (exactOnly) {
                    value.equals(trimmedNeedle, ignoreCase = true)
                } else {
                    // Never allow single-character or non-alphanumeric symbol tokens ("+", "✕", "×")
                    // to match via substring; require word boundaries for partial matches.
                    if (trimmedNeedle.length < 3 || !trimmedNeedle.any { it.isLetterOrDigit() }) {
                        false
                    } else {
                        containsWholeWordOrPhrase(value, trimmedNeedle)
                    }
                }
            }
        }
    }

    private fun containsWholeWordOrPhrase(haystack: String, needle: String): Boolean {
        var searchFrom = 0
        while (searchFrom <= haystack.length - needle.length) {
            val idx = haystack.indexOf(needle, startIndex = searchFrom, ignoreCase = true)
            if (idx < 0) return false
            val startBoundaryOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
            val endIdx = idx + needle.length
            val endBoundaryOk = endIdx == haystack.length || !haystack[endIdx].isLetterOrDigit()
            if (startBoundaryOk && endBoundaryOk) return true
            searchFrom = idx + 1
        }
        return false
    }

    private fun resolveActionTarget(
        node: UiNodeSnapshot,
        parentMap: Map<String, UiNodeSnapshot>,
        preferEditable: Boolean,
    ): UiNodeSnapshot {
        if (preferEditable && node.isEditTextLike) return node
        if (node.isClickable) return node
        var cursor: UiNodeSnapshot? = parentMap[node.nodePath]
        var hops = 0
        while (cursor != null && hops < 4) {
            if (cursor.isClickable && !isOwnOverlayNode(cursor)) {
                return cursor
            }
            cursor = parentMap[cursor.nodePath]
            hops++
        }
        return node
    }

    private fun buildParentMap(root: UiNodeSnapshot): Map<String, UiNodeSnapshot> {
        val map = HashMap<String, UiNodeSnapshot>(64)
        fun visit(parent: UiNodeSnapshot) {
            for (child in parent.children) {
                map[child.nodePath] = parent
                visit(child)
            }
        }
        visit(root)
        return map
    }
}
