package com.shofast.app.data.remote

import com.shofast.app.data.security.SecurePrefsManager
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * OkHttp interceptor for Coil's [coil.ImageLoader] that attaches the Device Bearer Token
 * STRICTLY when the outbound request origin (`scheme + host + port`) matches the user's
 * configured ShoFast server AND the request path starts with `/api/v1/`.
 *
 * This allows Coil to seamlessly fetch backend thumbnails (`/api/v1/thumbnails/{task_id}`) even
 * after short-lived `?exp=&sig=` HMAC signatures cached in Room expire, while guaranteeing the
 * Device Token is never leaked to external Shopee CDNs or mismatched origins.
 */
class OriginScopedAuthInterceptor(
    private val serverBaseUrlProvider: () -> String?,
    private val deviceTokenProvider: () -> String?,
) : Interceptor {

    constructor(securePrefs: SecurePrefsManager) : this(
        serverBaseUrlProvider = { securePrefs.getServerBaseUrl() },
        deviceTokenProvider = { securePrefs.getDeviceToken() },
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(HEADER_AUTHORIZATION) != null) {
            return chain.proceed(request)
        }
        if (!shouldAttachBearer(request.url, serverBaseUrlProvider())) {
            return chain.proceed(request)
        }
        val token = deviceTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return chain.proceed(request)

        val authenticatedRequest = request.newBuilder()
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .build()
        return chain.proceed(authenticatedRequest)
    }

    companion object {
        private const val HEADER_AUTHORIZATION = "Authorization"

        /**
         * Wire-level OkHttp network interceptor companion that strips `Authorization` if a server
         * redirect moves the request off the configured ShoFast origin or outside `<base>/api/v1/`
         * (e.g., same-host redirect from `/api/v1/thumbnails/...` to `/public/...`, where OkHttp's
         * built-in cross-host redirect stripping does not trigger).
         */
        fun redirectStripNetworkInterceptor(
            serverBaseUrlProvider: () -> String?,
        ): Interceptor = Interceptor { chain ->
            val request = chain.request()
            if (request.header(HEADER_AUTHORIZATION) != null &&
                !shouldAttachBearer(request.url, serverBaseUrlProvider())
            ) {
                chain.proceed(
                    request.newBuilder()
                        .removeHeader(HEADER_AUTHORIZATION)
                        .build(),
                )
            } else {
                chain.proceed(request)
            }
        }

        internal fun shouldAttachBearer(
            requestUrl: HttpUrl,
            serverBaseUrlRaw: String?,
        ): Boolean {
            val baseUrl = serverBaseUrlRaw?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()
                ?: return false
            if (baseUrl.username.isNotEmpty() || baseUrl.password.isNotEmpty()) return false
            if (requestUrl.username.isNotEmpty() || requestUrl.password.isNotEmpty()) return false

            val sameScheme = requestUrl.scheme.equals(baseUrl.scheme, ignoreCase = true)
            val sameHost = requestUrl.host.equals(baseUrl.host, ignoreCase = true)
            val samePort = requestUrl.port == baseUrl.port
            if (!sameScheme || !sameHost || !samePort) return false

            val basePrefix = baseUrl.encodedPath.trimEnd('/')
            val requiredApiPrefix = "$basePrefix/api/v1/"
            return requestUrl.encodedPath.startsWith(requiredApiPrefix)
        }
    }
}
