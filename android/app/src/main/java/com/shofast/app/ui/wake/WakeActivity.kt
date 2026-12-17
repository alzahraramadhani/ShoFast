package com.shofast.app.ui.wake

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction used by [com.shofast.app.service.AutopilotForegroundService] to wake the
 * lock screen before posting the high-priority unlock notification and to auto-finish
 * [WakeActivity] once the screen is unlocked (while the Overlay holds `FLAG_KEEP_SCREEN_ON`).
 */
interface WakeScreenController {
    fun wakeLockScreen()
    fun dismissWakeActivity()
}

internal class AndroidWakeScreenController(
    private val context: Context,
) : WakeScreenController {
    override fun wakeLockScreen() {
        WakeActivity.startToWakeScreen(context)
    }

    override fun dismissWakeActivity() {
        WakeActivity.finishIfRunning()
    }
}

/**
 * Translucent, zero-Chrome helper Activity that wakes the Samsung Galaxy A53/A54 display
 * when an ExactAlarm fires (API 26 & API 27+ compatible) WITHOUT requiring
 * `USE_FULL_SCREEN_INTENT`.
 *
 * Launched by [com.shofast.app.service.AutopilotForegroundService] BEFORE
 * [com.shofast.app.domain.autopilot.KeyguardPromptManager] so the lock-screen notification
 * is immediately visible, and automatically finished once the user unlocks (or grace window ends)
 * while [com.shofast.app.domain.autopilot.OverlayCountdownManager] takes over `FLAG_KEEP_SCREEN_ON`.
 */
class WakeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyWakeWindowFlags()
        activeInstanceRef.set(WeakReference(this))

        if (shouldAutoFinishOnStart.getAndSet(false) || intent?.getBooleanExtra(EXTRA_FINISH_NOW, false) == true) {
            finishCleanly()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_FINISH_NOW, false) == true || shouldAutoFinishOnStart.getAndSet(false)) {
            finishCleanly()
        } else {
            applyWakeWindowFlags()
        }
    }

    override fun onDestroy() {
        val current = activeInstanceRef.get()?.get()
        if (current === this) {
            activeInstanceRef.set(null)
        }
        super.onDestroy()
    }

    private fun applyWakeWindowFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun finishCleanly() {
        if (!isFinishing && !isDestroyed) {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val EXTRA_FINISH_NOW = "extra_finish_now"

        private val activeInstanceRef = AtomicReference<WeakReference<WakeActivity>?>(null)
        private val shouldAutoFinishOnStart = AtomicBoolean(false)

        fun buildWakeIntent(context: Context, finishNow: Boolean = false): Intent =
            Intent(context, WakeActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
                putExtra(EXTRA_FINISH_NOW, finishNow)
            }

        fun startToWakeScreen(context: Context) {
            shouldAutoFinishOnStart.set(false)
            runCatching {
                context.startActivity(buildWakeIntent(context, finishNow = false))
            }
        }

        fun finishIfRunning() {
            val activity = activeInstanceRef.getAndSet(null)?.get()
            if (activity != null) {
                shouldAutoFinishOnStart.set(false)
                activity.runOnUiThread {
                    activity.finishCleanly()
                }
            } else {
                // Close race window if startActivity() was dispatched right before finishIfRunning()
                shouldAutoFinishOnStart.set(true)
            }
        }

        internal fun resetStateForTest() {
            activeInstanceRef.set(null)
            shouldAutoFinishOnStart.set(false)
        }
    }
}
