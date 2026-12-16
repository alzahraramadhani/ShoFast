package com.shofast.app.data.worker

import com.shofast.app.data.remote.OriginScopedAuthInterceptor
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

sealed interface MediaDownloadOutcome {
    data class Success(
        val bytesOnDisk: Long,
        val contentType: String?,
        val resumedFromOffset: Long,
    ) : MediaDownloadOutcome

    data class AuthRejected(val statusCode: Int, val message: String) : MediaDownloadOutcome

    data class TransientFailure(val statusCode: Int?, val message: String) : MediaDownloadOutcome
}

/**
 * Origin-scoped, Range-resumable streaming HTTP downloader for ShoFast backend media
 * (`/api/v1/videos/download/{task_id}` and `/api/v1/thumbnails/{task_id}`).
 */
interface MediaDownloadClient {
    suspend fun downloadFileResumable(
        url: String,
        targetPartFile: File,
        allowRangeResume: Boolean = true,
    ): MediaDownloadOutcome
}

@Singleton
class OkHttpMediaDownloadClient internal constructor(
    private val okHttpClient: OkHttpClient,
    private val serverBaseUrlProvider: () -> String?,
) : MediaDownloadClient {

    @Inject
    constructor(
        securePrefs: SecurePrefsManager,
    ) : this(
        okHttpClient = buildStreamingOkHttpClient(
            serverBaseUrlProvider = { securePrefs.getServerBaseUrl() },
            deviceTokenProvider = { securePrefs.getDeviceToken() },
        ),
        serverBaseUrlProvider = { securePrefs.getServerBaseUrl() },
    )

    override suspend fun downloadFileResumable(
        url: String,
        targetPartFile: File,
        allowRangeResume: Boolean,
    ): MediaDownloadOutcome = withContext(Dispatchers.IO) {
        val parsedUrl = url.trim().toHttpUrlOrNull()
            ?: return@withContext MediaDownloadOutcome.TransientFailure(
                statusCode = null,
                message = "URL media tidak valid.",
            )

        // Security guard: never send authenticated media download outside configured ShoFast origin
        if (!OriginScopedAuthInterceptor.shouldAttachBearer(parsedUrl, serverBaseUrlProvider())) {
            return@withContext MediaDownloadOutcome.TransientFailure(
                statusCode = null,
                message = "URL media berada di luar origin server ShoFast yang terdaftar.",
            )
        }

        targetPartFile.parentFile?.mkdirs()

        val initialOffset = if (allowRangeResume && targetPartFile.exists() && targetPartFile.isFile) {
            targetPartFile.length().coerceAtLeast(0L)
        } else {
            0L
        }

        val firstAttempt = executeDownloadRequest(
            url = parsedUrl.toString(),
            targetPartFile = targetPartFile,
            rangeStart = initialOffset,
        )

        // If the server returned 416 Range Not Satisfiable (e.g. stale oversized .part), wipe .part & restart from 0
        if (firstAttempt is MediaDownloadOutcome.TransientFailure &&
            firstAttempt.statusCode == HTTP_RANGE_NOT_SATISFIABLE &&
            initialOffset > 0L
        ) {
            currentCoroutineContext().ensureActive()
            runCatching { targetPartFile.delete() }
            currentCoroutineContext().ensureActive()
            return@withContext executeDownloadRequest(
                url = parsedUrl.toString(),
                targetPartFile = targetPartFile,
                rangeStart = 0L,
            )
        }

        firstAttempt
    }

    private suspend fun executeDownloadRequest(
        url: String,
        targetPartFile: File,
        rangeStart: Long,
    ): MediaDownloadOutcome = coroutineScope {
        currentCoroutineContext().ensureActive()
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
        if (rangeStart > 0L) {
            requestBuilder.header("Range", "bytes=$rangeStart-")
        }

        val call = okHttpClient.newCall(requestBuilder.build())
        val finishedNormally = AtomicBoolean(false)
        // invokeOnCancellation fires synchronously on the cancelling thread as soon as the
        // enclosing coroutine enters Cancelling, immediately aborting a blocked OkHttp socket read.
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Nothing> { cont ->
                cont.invokeOnCancellation {
                    if (!finishedNormally.get()) {
                        call.cancel()
                    }
                }
            }
        }

        return@coroutineScope try {
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                val code = response.code
                val contentType = response.header("Content-Type")
                when (code) {
                    200 -> {
                        val body = response.body
                            ?: return@use MediaDownloadOutcome.TransientFailure(code, "Body respons kosong.")
                        writeStreamToFile(body.byteStream(), targetPartFile, append = false)
                        currentCoroutineContext().ensureActive()
                        val finalSize = targetPartFile.length()
                        if (finalSize <= 0L) {
                            MediaDownloadOutcome.TransientFailure(code, "File unduhan kosong (0 byte).")
                        } else {
                            MediaDownloadOutcome.Success(
                                bytesOnDisk = finalSize,
                                contentType = contentType,
                                resumedFromOffset = 0L,
                            )
                        }
                    }

                    206 -> {
                        val contentRange = response.header("Content-Range").orEmpty()
                        val expectedPrefix = "bytes $rangeStart-"
                        if (rangeStart <= 0L || !contentRange.startsWith(expectedPrefix, ignoreCase = true)) {
                            // Server returned an unexpected range offset; discard .part and retry clean
                            runCatching { targetPartFile.delete() }
                            return@use MediaDownloadOutcome.TransientFailure(
                                statusCode = code,
                                message = "Header Content-Range tidak sesuai offset lokal.",
                            )
                        }
                        val body = response.body
                            ?: return@use MediaDownloadOutcome.TransientFailure(code, "Body respons 206 kosong.")
                        writeStreamToFile(body.byteStream(), targetPartFile, append = true)
                        currentCoroutineContext().ensureActive()
                        val finalSize = targetPartFile.length()
                        if (finalSize <= 0L) {
                            MediaDownloadOutcome.TransientFailure(code, "File unduhan kosong setelah resume.")
                        } else {
                            MediaDownloadOutcome.Success(
                                bytesOnDisk = finalSize,
                                contentType = contentType,
                                resumedFromOffset = rangeStart,
                            )
                        }
                    }

                    401, 403 -> MediaDownloadOutcome.AuthRejected(
                        statusCode = code,
                        message = "Autentikasi perangkat ditolak (HTTP $code).",
                    )

                    HTTP_RANGE_NOT_SATISFIABLE -> MediaDownloadOutcome.TransientFailure(
                        statusCode = code,
                        message = "Range tidak valid (HTTP 416).",
                    )

                    else -> MediaDownloadOutcome.TransientFailure(
                        statusCode = code,
                        message = "Gagal mengunduh media (HTTP $code).",
                    )
                }
            }
        } catch (ex: CancellationException) {
            call.cancel()
            throw ex
        } catch (ex: IOException) {
            currentCoroutineContext().ensureActive()
            MediaDownloadOutcome.TransientFailure(
                statusCode = null,
                message = LogRedactor.redact(ex.message ?: "Koneksi terputus saat mengunduh media."),
            )
        } catch (ex: Exception) {
            currentCoroutineContext().ensureActive()
            MediaDownloadOutcome.TransientFailure(
                statusCode = null,
                message = LogRedactor.redact(ex.message ?: "Error tidak terduga saat mengunduh media."),
            )
        } finally {
            finishedNormally.set(true)
            cancelWatcher.cancel()
        }
    }

    private suspend fun writeStreamToFile(
        inputStream: java.io.InputStream,
        targetFile: File,
        append: Boolean,
    ) {
        inputStream.use { input ->
            FileOutputStream(targetFile, append).use { output ->
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    currentCoroutineContext().ensureActive()
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        internal const val STREAM_READ_TIMEOUT_SECONDS = 180L

        internal fun buildStreamingOkHttpClient(
            serverBaseUrlProvider: () -> String?,
            deviceTokenProvider: () -> String?,
        ): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(STREAM_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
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
