package com.shofast.app.domain.autopilot

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.shofast.app.MainActivity
import com.shofast.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central notification channel & builder helper for ShoFast Autopilot FGS,
 * Phase 6 ready notifications, Keyguard unlock prompts (IMPORTANCE_HIGH + VISIBILITY_PUBLIC,
 * POST_NOTIFICATIONS only — no USE_FULL_SCREEN_INTENT until Phase 7.1), and error alerts.
 */
@Singleton
class AutopilotNotificationHelper @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    fun ensureChannelsCreated() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val fgsChannel = NotificationChannel(
            CHANNEL_AUTOPILOT_FGS,
            "ShoFast Autopilot Aktif",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Notifikasi persisten saat layanan penjadwalan ShoFast sedang berjalan."
            setShowBadge(false)
        }

        val infoChannel = NotificationChannel(
            CHANNEL_AUTOPILOT_INFO,
            "Status Persiapan Autopilot",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Informasi kesiapan video terjadwal ShoFast."
        }

        val keyguardChannel = NotificationChannel(
            CHANNEL_KEYGUARD_PROMPT,
            "Pengingat Buka Kunci Layar",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifikasi prioritas tinggi saat jadwal posting tiba dan layar terkunci PIN/Sidik Jari."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
        }

        val errorChannel = NotificationChannel(
            CHANNEL_AUTOPILOT_ERROR,
            "Peringatan & Error Autopilot",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Peringatan saat upload gagal, Captcha terdeteksi, atau layar terkunci melebihi batas waktu."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
        }

        manager.createNotificationChannels(
            listOf(fgsChannel, infoChannel, keyguardChannel, errorChannel),
        )
    }

    fun buildForegroundServiceNotification(
        sequenceNumber: Long?,
        statusText: String = "Menyiapkan eksekusi jadwal ShoFast...",
    ): Notification {
        ensureChannelsCreated()
        val title = if (sequenceNumber != null) {
            "ShoFast Autopilot — Video #$sequenceNumber"
        } else {
            "ShoFast Autopilot Aktif"
        }
        return NotificationCompat.Builder(context, CHANNEL_AUTOPILOT_FGS)
            .setSmallIcon(R.drawable.ic_notification_shofast)
            .setContentTitle(title)
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(buildOpenAppPendingIntent())
            .build()
    }

    fun buildPreDownloadNotification(
        statusText: String = "Menyiapkan video ShoFast di latar belakang...",
    ): Notification {
        ensureChannelsCreated()
        return NotificationCompat.Builder(context, CHANNEL_AUTOPILOT_FGS)
            .setSmallIcon(R.drawable.ic_notification_shofast)
            .setContentTitle("ShoFast Sinkronisasi & Unduhan")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(buildOpenAppPendingIntent())
            .build()
    }

    fun showPhase6ReadyNotification(sequenceNumber: Long): Boolean {
        ensureChannelsCreated()
        val message = "Video #$sequenceNumber siap — Overlay & Accessibility terhubung di Fase 7"
        val notification = NotificationCompat.Builder(context, CHANNEL_AUTOPILOT_INFO)
            .setSmallIcon(R.drawable.ic_notification_shofast)
            .setContentTitle("Video #$sequenceNumber Siap Diposting")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(buildOpenAppPendingIntent())
            .build()

        return notifySafely(NOTIFICATION_ID_PHASE6_INFO_BASE + (sequenceNumber.toInt() and 0x0FFF), notification)
    }

    fun showKeyguardUnlockPromptNotification(sequenceNumber: Long): Boolean {
        ensureChannelsCreated()
        val message = "Waktunya Posting Video #$sequenceNumber — Buka kunci layar untuk memulai"
        val notification = NotificationCompat.Builder(context, CHANNEL_KEYGUARD_PROMPT)
            .setSmallIcon(R.drawable.ic_notification_shofast)
            .setContentTitle("Waktunya Posting Video #$sequenceNumber")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(buildOpenAppPendingIntent())
            .build()

        return notifySafely(NOTIFICATION_ID_KEYGUARD_PROMPT, notification)
    }

    fun cancelKeyguardUnlockPromptNotification() {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_KEYGUARD_PROMPT)
        }
    }

    fun showAutopilotErrorNotification(
        sequenceNumber: Long,
        title: String,
        message: String,
        accentColor: Int = COLOR_SHOFAST_RED,
    ): Boolean {
        ensureChannelsCreated()
        val notification = NotificationCompat.Builder(context, CHANNEL_AUTOPILOT_ERROR)
            .setSmallIcon(R.drawable.ic_notification_shofast)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(buildOpenAppPendingIntent())
            .build()

        return notifySafely(NOTIFICATION_ID_ERROR_BASE + (sequenceNumber.toInt() and 0x0FFF), notification)
    }

    /**
     * Posts a high-priority red (`#CD2F34`) alert notification when Captcha or Shopee Login
     * verification is detected mid-upload (zero auto-retry; manual check required).
     */
    fun showCaptchaOrLoginAlertNotification(
        sequenceNumber: Long,
        keywordMatched: String,
    ): Boolean {
        return showAutopilotErrorNotification(
            sequenceNumber = sequenceNumber,
            title = "⚠️ Shopee Meminta Verifikasi / Login",
            message = "Otomasi Video #$sequenceNumber dihentikan seketika (terdeteksi '$keywordMatched'). " +
                "Tidak ada auto-retry — buka aplikasi Shopee secara manual untuk memeriksa akun.",
            accentColor = COLOR_SHOFAST_RED,
        )
    }

    private fun notifySafely(notificationId: Int, notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            true
        }.getOrDefault(false)
    }

    private fun buildOpenAppPendingIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_APP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_AUTOPILOT_FGS = "shofast_autopilot_fgs"
        const val CHANNEL_AUTOPILOT_INFO = "shofast_autopilot_info"
        const val CHANNEL_KEYGUARD_PROMPT = "shofast_keyguard_prompt"
        const val CHANNEL_AUTOPILOT_ERROR = "shofast_autopilot_error"

        const val NOTIFICATION_ID_FGS = 4101
        const val NOTIFICATION_ID_KEYGUARD_PROMPT = 4102
        const val NOTIFICATION_ID_PRE_DOWNLOAD_FGS = 4103
        const val COLOR_SHOFAST_RED = 0xFFCD2F34.toInt()
        private const val NOTIFICATION_ID_PHASE6_INFO_BASE = 4200
        private const val NOTIFICATION_ID_ERROR_BASE = 4500
        private const val REQUEST_CODE_OPEN_APP = 4100
    }
}
