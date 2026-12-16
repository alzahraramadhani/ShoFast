package com.shofast.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dynamically registered receiver listening exclusively for the protected system broadcast
 * [Intent.ACTION_USER_PRESENT] when the user unlocks their daily phone (PIN / Fingerprint).
 *
 * Registered with [ContextCompat.RECEIVER_NOT_EXPORTED] on Android 13-15 so third-party apps
 * cannot spoof unlock events while protected system broadcasts continue to be delivered.
 */
class UserPresentReceiver(
    private val onUserPresent: () -> Unit,
) : BroadcastReceiver() {

    private val delivered = AtomicBoolean(false)

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != Intent.ACTION_USER_PRESENT) return
        if (delivered.compareAndSet(false, true)) {
            onUserPresent()
        }
    }

    companion object {
        fun register(context: Context, receiver: UserPresentReceiver) {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        fun unregisterSafely(context: Context, receiver: UserPresentReceiver) {
            runCatching {
                context.unregisterReceiver(receiver)
            }
        }
    }
}
