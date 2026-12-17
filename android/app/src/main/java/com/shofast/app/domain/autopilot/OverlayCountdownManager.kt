package com.shofast.app.domain.autopilot

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.shofast.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

sealed interface OverlayCountdownDecision {
    data class ProceedNow(val manualTap: Boolean) : OverlayCountdownDecision
    data object Snooze5Minutes : OverlayCountdownDecision
    data object CancelAutoReschedule : OverlayCountdownDecision
    data object PermissionMissing : OverlayCountdownDecision
}

/**
 * Abstraction over Android [WindowManager] overlay attachment & permission checks
 * so countdown, Mini HUD, and view-teardown safety are 100% unit-testable.
 */
interface OverlayWindowHost {
    fun canDrawOverlays(): Boolean
    fun attachView(view: View, params: WindowManager.LayoutParams): Boolean
    fun detachView(view: View)
}

internal class AndroidOverlayWindowHost(
    private val context: Context,
) : OverlayWindowHost {

    private val windowManager: WindowManager?
        get() = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    override fun canDrawOverlays(): Boolean = runCatching {
        Settings.canDrawOverlays(context)
    }.getOrDefault(false)

    override fun attachView(view: View, params: WindowManager.LayoutParams): Boolean {
        val wm = windowManager ?: return false
        return runCatching {
            wm.addView(view, params)
            true
        }.getOrDefault(false)
    }

    override fun detachView(view: View) {
        val wm = windowManager ?: return
        runCatching {
            wm.removeViewImmediate(view)
        }.onFailure {
            runCatching { wm.removeView(view) }
        }
    }
}

/**
 * Manages the ShoFast Floating Countdown Overlay (10s) and Mini Floating HUD (`1/7`..`7/7` + `[STOP]`)
 * using lightweight programmatic Android Views styled with bundled `Plus Jakarta Sans` and
 * exact Figma hex tokens (`#CD2F34`, `#161719`, `#FFFFFF`).
 *
 * - Holds `FLAG_KEEP_SCREEN_ON` once active (allowing [com.shofast.app.ui.wake.WakeActivity] to finish).
 * - Positioned at top-center (`Gravity.TOP | Gravity.CENTER_HORIZONTAL`), safely away from
 *   Shopee Video's four corner action buttons to prevent Accessibility HUD self-tap.
 * - All `WindowManager` operations are marshaled onto the Main thread and guarded against
 *   `IllegalArgumentException` / `View not attached` / `BadTokenException`.
 */
@Singleton
class OverlayCountdownManager internal constructor(
    private val context: Context,
    private val windowHost: OverlayWindowHost,
    private val mainDispatcher: CoroutineDispatcher,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        context = context,
        windowHost = AndroidOverlayWindowHost(context),
        mainDispatcher = Dispatchers.Main.immediate,
    )

    private val attachedViewRef = AtomicReference<View?>(null)
    private val hudStepTextRef = AtomicReference<TextView?>(null)
    private val hudLabelTextRef = AtomicReference<TextView?>(null)
    private val hudSequenceNumberRef = AtomicReference<Long?>(null)

    fun isOverlayAttached(): Boolean = attachedViewRef.get() != null

    /**
     * Displays the 10-second floating countdown card and suspends until the timer hits 0 or the
     * user taps `[Tunda 5 Menit]`, `[Batal]`, or `[Jalan Sekarang]`.
     */
    suspend fun awaitCountdownDecision(
        sequenceNumber: Long,
        videoTitle: String,
        countdownSeconds: Int = DEFAULT_COUNTDOWN_SECONDS,
        tickIntervalMs: Long = DEFAULT_TICK_INTERVAL_MS,
    ): OverlayCountdownDecision {
        if (!windowHost.canDrawOverlays()) {
            return OverlayCountdownDecision.PermissionMissing
        }

        val totalSeconds = countdownSeconds.coerceAtLeast(1)
        val decision = CompletableDeferred<OverlayCountdownDecision>()
        val cleanTitle = videoTitle.trim().ifEmpty { "Video #$sequenceNumber" }
            .let { if (it.length > 34) it.take(31) + "..." else it }

        var messageView: TextView? = null
        var countdownBadgeView: TextView? = null

        val attached = withContext(mainDispatcher) {
            dismissInternalOnMain()
            val built = buildCountdownView(
                sequenceNumber = sequenceNumber,
                shortTitle = cleanTitle,
                initialSeconds = totalSeconds,
                onSnooze = { decision.complete(OverlayCountdownDecision.Snooze5Minutes) },
                onCancel = { decision.complete(OverlayCountdownDecision.CancelAutoReschedule) },
                onProceedNow = { decision.complete(OverlayCountdownDecision.ProceedNow(manualTap = true)) },
            )
            messageView = built.messageText
            countdownBadgeView = built.secondsBadge
            val params = buildCountdownLayoutParams()
            if (windowHost.attachView(built.root, params)) {
                attachedViewRef.set(built.root)
                true
            } else {
                false
            }
        }

        if (!attached) {
            return OverlayCountdownDecision.PermissionMissing
        }

        return try {
            withContext(mainDispatcher) {
                val tickerJob = launch {
                    var remaining = totalSeconds
                    while (isActive && remaining > 0 && !decision.isCompleted) {
                        messageView?.text = formatCountdownMessage(cleanTitle, remaining)
                        countdownBadgeView?.text = "${remaining} dtk"
                        delay(tickIntervalMs)
                        remaining--
                    }
                    if (!decision.isCompleted) {
                        decision.complete(OverlayCountdownDecision.ProceedNow(manualTap = false))
                    }
                }
                try {
                    decision.await()
                } finally {
                    tickerJob.cancel()
                }
            }
        } finally {
            withContext(NonCancellable + mainDispatcher) {
                dismissInternalOnMain()
            }
        }
    }

    /**
     * Displays the compact Mini Floating HUD (`1/7` .. `7/7` + emergency red `[STOP]`)
     * positioned at top-center away from Shopee's corner buttons.
     */
    suspend fun showMiniHud(
        sequenceNumber: Long,
        initialStep: Int = 1,
        totalSteps: Int = TOTAL_AUTOPILOT_STEPS,
        initialLabel: String = "Membuka Shopee...",
        onEmergencyStop: () -> Unit,
    ): Boolean {
        if (!windowHost.canDrawOverlays()) return false

        return withContext(mainDispatcher) {
            dismissInternalOnMain()
            val built = buildMiniHudView(
                sequenceNumber = sequenceNumber,
                step = initialStep,
                totalSteps = totalSteps,
                stepLabel = initialLabel,
                onStopClick = onEmergencyStop,
            )
            val params = buildMiniHudLayoutParams()
            if (windowHost.attachView(built.root, params)) {
                attachedViewRef.set(built.root)
                hudStepTextRef.set(built.stepBadge)
                hudLabelTextRef.set(built.labelText)
                hudSequenceNumberRef.set(sequenceNumber)
                true
            } else {
                false
            }
        }
    }

    /**
     * Updates the live progress step (`1/7` .. `7/7`) on the currently visible Mini Floating HUD.
     */
    suspend fun updateMiniHudProgress(
        step: Int,
        totalSteps: Int = TOTAL_AUTOPILOT_STEPS,
        label: String,
    ) {
        withContext(mainDispatcher) {
            val safeStep = step.coerceIn(1, totalSteps.coerceAtLeast(1))
            hudStepTextRef.get()?.text = "$safeStep/$totalSteps"
            val seq = hudSequenceNumberRef.get()
            hudLabelTextRef.get()?.text = if (seq != null) "Video #$seq • $label" else label
        }
    }

    /**
     * Safely detaches whichever overlay (Countdown or Mini HUD) is currently attached.
     * Idempotent and safe to invoke from `finally` or `Service.onDestroy()`.
     */
    suspend fun dismiss() {
        withContext(NonCancellable + mainDispatcher) {
            dismissInternalOnMain()
        }
    }

    private fun dismissInternalOnMain() {
        hudStepTextRef.set(null)
        hudLabelTextRef.set(null)
        hudSequenceNumberRef.set(null)
        val existing = attachedViewRef.getAndSet(null)
        if (existing != null) {
            windowHost.detachView(existing)
        }
    }

    private data class CountdownViewRefs(
        val root: View,
        val messageText: TextView,
        val secondsBadge: TextView,
    )

    private data class MiniHudViewRefs(
        val root: View,
        val stepBadge: TextView,
        val labelText: TextView,
    )

    private fun buildCountdownView(
        sequenceNumber: Long,
        shortTitle: String,
        initialSeconds: Int,
        onSnooze: () -> Unit,
        onCancel: () -> Unit,
        onProceedNow: () -> Unit,
    ): CountdownViewRefs {
        val boldFont = loadFontOrDefault(R.font.plus_jakarta_sans_bold, Typeface.BOLD)
        val semiBoldFont = loadFontOrDefault(R.font.plus_jakarta_sans_semibold, Typeface.BOLD)
        val mediumFont = loadFontOrDefault(R.font.plus_jakarta_sans_medium, Typeface.NORMAL)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG_COUNTDOWN_ROOT
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRectDrawable(
                fillColor = COLOR_NAV_DARK_PILL,
                cornerRadiusPx = dp(20).toFloat(),
                strokeWidthPx = dp(1),
                strokeColor = COLOR_BORDER_DARK,
            )
            elevation = dp(10).toFloat()
        }

        // Top header row: Title + live seconds pill
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = "ShoFast Autopilot • Video #$sequenceNumber"
            setTextColor(COLOR_SURFACE_WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = boldFont
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val secondsBadge = TextView(context).apply {
            tag = TAG_COUNTDOWN_SECONDS
            text = "${initialSeconds} dtk"
            setTextColor(COLOR_SURFACE_WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = boldFont
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedRectDrawable(
                fillColor = COLOR_SHOFAST_RED,
                cornerRadiusPx = dp(999).toFloat(),
            )
        }
        headerRow.addView(titleView)
        headerRow.addView(secondsBadge)
        root.addView(headerRow)

        val messageView = TextView(context).apply {
            tag = TAG_COUNTDOWN_MESSAGE
            text = formatCountdownMessage(shortTitle, initialSeconds)
            setTextColor(COLOR_LIGHT_GRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = mediumFont
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(12)
            }
        }
        root.addView(messageView)

        // Action row: [Tunda 5 Menit] [Batal] [Jalan Sekarang]
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val snoozeButton = buildActionPillButton(
            label = "Tunda 5 Menit",
            tagName = TAG_BTN_SNOOZE,
            bgColor = COLOR_DARK_BUTTON_BG,
            textColor = COLOR_SURFACE_WHITE,
            strokeColor = COLOR_BORDER_DARK,
            font = semiBoldFont,
            onClick = onSnooze,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dp(6)
            }
        }

        val cancelButton = buildActionPillButton(
            label = "Batal",
            tagName = TAG_BTN_CANCEL,
            bgColor = COLOR_SHOFAST_RED_SOFT,
            textColor = COLOR_SHOFAST_RED,
            strokeColor = COLOR_SHOFAST_RED,
            font = boldFont,
            onClick = onCancel,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                marginEnd = dp(6)
            }
        }

        val proceedButton = buildActionPillButton(
            label = "Jalan Sekarang",
            tagName = TAG_BTN_PROCEED,
            bgColor = COLOR_SHOFAST_RED,
            textColor = COLOR_SURFACE_WHITE,
            strokeColor = COLOR_SHOFAST_RED,
            font = boldFont,
            onClick = onProceedNow,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f)
        }

        actionsRow.addView(snoozeButton)
        actionsRow.addView(cancelButton)
        actionsRow.addView(proceedButton)
        root.addView(actionsRow)

        return CountdownViewRefs(
            root = root,
            messageText = messageView,
            secondsBadge = secondsBadge,
        )
    }

    private fun buildMiniHudView(
        sequenceNumber: Long,
        step: Int,
        totalSteps: Int,
        stepLabel: String,
        onStopClick: () -> Unit,
    ): MiniHudViewRefs {
        val boldFont = loadFontOrDefault(R.font.plus_jakarta_sans_bold, Typeface.BOLD)
        val mediumFont = loadFontOrDefault(R.font.plus_jakarta_sans_medium, Typeface.NORMAL)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = TAG_MINI_HUD_ROOT
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = roundedRectDrawable(
                fillColor = COLOR_NAV_DARK_PILL,
                cornerRadiusPx = dp(999).toFloat(),
                strokeWidthPx = dp(1),
                strokeColor = COLOR_BORDER_DARK,
            )
            elevation = dp(8).toFloat()
        }

        val stepBadge = TextView(context).apply {
            tag = TAG_HUD_STEP
            text = "$step/$totalSteps"
            setTextColor(COLOR_SURFACE_WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = boldFont
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundedRectDrawable(
                fillColor = COLOR_DARK_BUTTON_BG,
                cornerRadiusPx = dp(999).toFloat(),
            )
        }

        val labelText = TextView(context).apply {
            tag = TAG_HUD_LABEL
            text = "Video #$sequenceNumber • $stepLabel"
            setTextColor(COLOR_SURFACE_WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = mediumFont
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(170)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(10)
            }
        }

        val stopButton = buildActionPillButton(
            label = "STOP",
            tagName = TAG_BTN_STOP,
            bgColor = COLOR_SHOFAST_RED,
            textColor = COLOR_SURFACE_WHITE,
            strokeColor = COLOR_SHOFAST_RED,
            font = boldFont,
            onClick = onStopClick,
        ).apply {
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }

        root.addView(stepBadge)
        root.addView(labelText)
        root.addView(stopButton)

        return MiniHudViewRefs(
            root = root,
            stepBadge = stepBadge,
            labelText = labelText,
        )
    }

    private fun buildActionPillButton(
        label: String,
        tagName: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int,
        font: Typeface,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = tagName
        text = label
        gravity = Gravity.CENTER
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = font
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = false
        setPadding(dp(8), dp(9), dp(8), dp(9))
        background = roundedRectDrawable(
            fillColor = bgColor,
            cornerRadiusPx = dp(999).toFloat(),
            strokeWidthPx = dp(1),
            strokeColor = strokeColor,
        )
        setOnClickListener { onClick() }
    }

    internal fun buildCountdownLayoutParams(): WindowManager.LayoutParams {
        val screenWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(dp(320))
        val targetWidth = (screenWidth - dp(28)).coerceIn(dp(290), dp(420))
        return WindowManager.LayoutParams(
            targetWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
        }
    }

    internal fun buildMiniHudLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Top-center safely clears Shopee Video's 4 corners (X/Back, Next/Sound, Gallery, Record/Post)
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(32)
        }

    private fun roundedRectDrawable(
        fillColor: Int,
        cornerRadiusPx: Float,
        strokeWidthPx: Int = 0,
        strokeColor: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerRadiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun loadFontOrDefault(fontResId: Int, fallbackStyle: Int): Typeface =
        runCatching { ResourcesCompat.getFont(context, fontResId) }.getOrNull()
            ?: Typeface.defaultFromStyle(fallbackStyle)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt().coerceAtLeast(1)

    companion object {
        const val DEFAULT_COUNTDOWN_SECONDS = 10
        const val DEFAULT_TICK_INTERVAL_MS = 1_000L
        const val TOTAL_AUTOPILOT_STEPS = 7

        // Exact Figma hex tokens (Docs/06 & Docs/09)
        const val COLOR_SHOFAST_RED = 0xFFCD2F34.toInt()
        const val COLOR_NAV_DARK_PILL = 0xFF161719.toInt()
        const val COLOR_SURFACE_WHITE = 0xFFFFFFFF.toInt()
        const val COLOR_SHOFAST_RED_SOFT = 0xFFFDECEB.toInt()
        private const val COLOR_LIGHT_GRAY = 0xFFE6E8EC.toInt()
        private const val COLOR_DARK_BUTTON_BG = 0xFF26282C.toInt()
        private const val COLOR_BORDER_DARK = 0xFF34373D.toInt()

        // Stable tags for deterministic View testing
        const val TAG_COUNTDOWN_ROOT = "shofast_overlay_countdown_root"
        const val TAG_COUNTDOWN_MESSAGE = "shofast_overlay_countdown_message"
        const val TAG_COUNTDOWN_SECONDS = "shofast_overlay_countdown_seconds"
        const val TAG_BTN_SNOOZE = "shofast_overlay_btn_snooze"
        const val TAG_BTN_CANCEL = "shofast_overlay_btn_cancel"
        const val TAG_BTN_PROCEED = "shofast_overlay_btn_proceed"
        const val TAG_MINI_HUD_ROOT = "shofast_overlay_mini_hud_root"
        const val TAG_HUD_STEP = "shofast_overlay_hud_step"
        const val TAG_HUD_LABEL = "shofast_overlay_hud_label"
        const val TAG_BTN_STOP = "shofast_overlay_btn_stop"

        fun formatCountdownMessage(title: String, remainingSeconds: Int): String =
            "Autopilot ShoFast akan memposting: $title dalam $remainingSeconds dtk"
    }
}
