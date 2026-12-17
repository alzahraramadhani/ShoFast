package com.shofast.app.domain.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.SecureRandom
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Abstraction for waiting humanized delays so production uses real `kotlinx.coroutines.delay`
 * while unit tests can record every delay duration without sleeping real seconds.
 */
fun interface HumanizerDelayer {
    suspend fun awaitDelay(delayMs: Long)
}

/**
 * Anti-Bot Humanization Engine (AGENTS.md Rule #4 & Docs/05 Section 6):
 * - Every automation action passes through `humanDelay()` (`1.8s–4.2s` default, `SecureRandom`).
 * - Coordinate taps apply `±12px` jitter safely clamped inside node bounds and humanized touch
 *   stroke durations (`65–120ms`).
 */
@Singleton
class Humanizer internal constructor(
    private val random: Random,
    private val delayer: HumanizerDelayer,
) {

    @Inject
    constructor() : this(
        random = SecureRandom(),
        delayer = HumanizerDelayer { ms -> delay(ms) },
    )

    fun computeHumanDelayMs(
        minMs: Long = DEFAULT_MIN_DELAY_MS,
        maxMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long {
        require(minMs >= 0L && maxMs >= minMs) {
            "Rentang delay Humanizer tidak valid: [$minMs, $maxMs]."
        }
        if (minMs == maxMs) return minMs
        val span = maxMs - minMs + 1L
        val offset = (random.nextDouble() * span).toLong().coerceIn(0L, maxMs - minMs)
        return minMs + offset
    }

    suspend fun humanDelay(
        minMs: Long = DEFAULT_MIN_DELAY_MS,
        maxMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long {
        val chosenMs = computeHumanDelayMs(minMs, maxMs)
        delayer.awaitDelay(chosenMs)
        return chosenMs
    }

    fun computeJitteredTapPoint(bounds: NodeBounds): Pair<Float, Float> {
        val jitterX = random.nextInt(JITTER_SPAN_PX) - JITTER_RADIUS_PX // -12 .. +12
        val jitterY = random.nextInt(JITTER_SPAN_PX) - JITTER_RADIUS_PX

        val safeMinX = bounds.left + EDGE_INSET_PX
        val safeMaxX = bounds.right - EDGE_INSET_PX
        val targetX = if (safeMinX <= safeMaxX) {
            (bounds.centerX + jitterX).coerceIn(safeMinX, safeMaxX)
        } else {
            bounds.centerX.coerceAtLeast(0)
        }

        val safeMinY = bounds.top + EDGE_INSET_PX
        val safeMaxY = bounds.bottom - EDGE_INSET_PX
        val targetY = if (safeMinY <= safeMaxY) {
            (bounds.centerY + jitterY).coerceIn(safeMinY, safeMaxY)
        } else {
            bounds.centerY.coerceAtLeast(0)
        }

        return targetX.toFloat() to targetY.toFloat()
    }

    fun computeJitteredTapPoint(rect: Rect): Pair<Float, Float> =
        computeJitteredTapPoint(
            NodeBounds(
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
            ),
        )

    fun computeGestureDurationMs(): Long {
        val span = (MAX_GESTURE_DURATION_MS - MIN_GESTURE_DURATION_MS + 1L).toInt()
        return MIN_GESTURE_DURATION_MS + random.nextInt(span).toLong()
    }

    suspend fun tapBoundsWithJitter(
        service: AccessibilityService,
        bounds: NodeBounds,
    ): Boolean {
        if (!bounds.isValidForTap) return false
        val (targetX, targetY) = computeJitteredTapPoint(bounds)
        val durationMs = computeGestureDurationMs()

        val path = Path().apply { moveTo(targetX, targetY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()

        return suspendCancellableCoroutine { cont ->
            val dispatched = runCatching {
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null,
                )
            }.getOrDefault(false)

            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    companion object {
        const val DEFAULT_MIN_DELAY_MS = 1_800L
        const val DEFAULT_MAX_DELAY_MS = 4_200L
        const val JITTER_RADIUS_PX = 12
        private const val JITTER_SPAN_PX = JITTER_RADIUS_PX * 2 + 1 // 25 -> [-12..+12]
        private const val EDGE_INSET_PX = 2
        const val MIN_GESTURE_DURATION_MS = 65L
        const val MAX_GESTURE_DURATION_MS = 120L
    }
}
