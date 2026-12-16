package com.shofast.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.shofast.app.data.remote.OriginScopedAuthInterceptor
import com.shofast.app.data.security.SecurePrefsManager
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class ShoFastApplication : Application(), ImageLoaderFactory {

    @Inject
    lateinit var securePrefsManager: Lazy<SecurePrefsManager>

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
