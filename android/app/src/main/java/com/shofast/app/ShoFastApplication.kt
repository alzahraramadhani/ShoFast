package com.shofast.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.remote.OriginScopedAuthInterceptor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import com.shofast.app.service.AutopilotForegroundService
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class ShoFastApplication : Application(), ImageLoaderFactory, Configuration.Provider {

    @Inject
    lateinit var securePrefsManager: Lazy<SecurePrefsManager>

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var preDownloadScheduler: Lazy<PreDownloadScheduler>

    @Inject
    lateinit var exactAlarmScheduler: Lazy<ExactAlarmScheduler>

    @Inject
    lateinit var mediaStoreHelper: Lazy<MediaStoreHelper>

    private val appStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        runCatching {
            if (securePrefsManager.get().isPaired()) {
                preDownloadScheduler.get().ensurePeriodicSyncScheduled()
                appStartupScope.launch {
                    runColdStartCrashRecovery()
                }
            }
        }
    }

    internal suspend fun runColdStartCrashRecovery() {
        val activeIds = AutopilotForegroundService.currentActiveQueueId()?.let { setOf(it) } ?: emptySet()
        runCatching {
            mediaStoreHelper.get().sweepOrphanedPublishedShoFastMedia(activeQueueIds = activeIds)
        }
        runCatching {
            exactAlarmScheduler.get().reconcileAlarmsForCurrentDevice(reason = "app_cold_start")
        }
    }

    override fun newImageLoader(): ImageLoader {
        val okHttpClient = buildCoilOkHttpClient(
            serverBaseUrlProvider = { securePrefsManager.get().getServerBaseUrl() },
            deviceTokenProvider = { securePrefsManager.get().getDeviceToken() },
        )

        return ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
            .respectCacheHeaders(false)
            .build()
    }

    companion object {
        internal fun buildCoilOkHttpClient(
            serverBaseUrlProvider: () -> String?,
            deviceTokenProvider: () -> String?,
        ): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(
                OriginScopedAuthInterceptor(
                    serverBaseUrlProvider = serverBaseUrlProvider,
                    deviceTokenProvider = deviceTokenProvider,
                ),
            )
            .addNetworkInterceptor(
                OriginScopedAuthInterceptor.redirectStripNetworkInterceptor(
                    serverBaseUrlProvider = serverBaseUrlProvider,
                ),
            )
            .build()
    }
}
