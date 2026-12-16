package com.shofast.app.data.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class PublishedMediaResult(
    val queueId: String,
    val mediaUri: Uri,
    val displayName: String,
    val bytesWritten: Long,
    val publishedAtEpochSeconds: Long,
)

data class MediaCleanupResult(
    val publishedMediaDeleted: Boolean,
    val fallbackPublishedDeletedCount: Int,
    val stagingVideoDeleted: Boolean,
    val stagingPartDeleted: Boolean,
    val thumbnailDeleted: Boolean,
)

/**
 * Abstraction over Android MediaStore / MediaScanner operations so [MediaStoreHelper]
 * can be thoroughly unit-tested for `IS_PENDING = 1 -> 0` transitions, rollback on copy
 * failure, fallback sweeps, and legacy API 26-28 behavior.
 */
interface MediaStorePlatformAdapter {
    val sdkInt: Int

    fun insertPendingVideo(values: ContentValues): Uri?

    fun openOutputStream(uri: Uri): OutputStream?

    fun updateVideo(uri: Uri, values: ContentValues): Int

    fun deleteUri(uri: Uri): Int

    fun queryShoFastPublishedUris(displayNamePrefix: String): List<Pair<Uri, String>>

    fun resolveLegacyShoFastDirectory(): File

    suspend fun scanFile(path: String, mimeType: String): Uri?
}

internal class AndroidMediaStorePlatformAdapter(
    private val context: Context,
) : MediaStorePlatformAdapter {

    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    override fun insertPendingVideo(values: ContentValues): Uri? {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        return context.contentResolver.insert(collection, values)
    }

    override fun openOutputStream(uri: Uri): OutputStream? =
        context.contentResolver.openOutputStream(uri, "w")

    override fun updateVideo(uri: Uri, values: ContentValues): Int =
        context.contentResolver.update(uri, values, null, null)

    override fun deleteUri(uri: Uri): Int =
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: SecurityException) {
            0
        } catch (_: IllegalArgumentException) {
            0
        }

    override fun queryShoFastPublishedUris(displayNamePrefix: String): List<Pair<Uri, String>> {
        val results = mutableListOf<Pair<Uri, String>>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
        )
        val selection: String
        val selectionArgs: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND " +
                "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
            selectionArgs = arrayOf(
                "%${Environment.DIRECTORY_MOVIES}/$PUBLIC_SHOFAST_SUBDIR%",
                "$displayNamePrefix%",
            )
        } else {
            selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
            selectionArgs = arrayOf("$displayNamePrefix%")
        }

        try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                if (idIdx >= 0 && nameIdx >= 0) {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIdx)
                        val name = cursor.getString(nameIdx).orEmpty()
                        val itemUri = ContentUris.withAppendedId(collection, id)
                        results.add(itemUri to name)
                    }
                }
            }
        } catch (_: SecurityException) {
            // Read permission not granted yet; skip fallback query cleanly
        } catch (_: Exception) {
            // Best-effort sweep
        }
        return results
    }

    @Suppress("DEPRECATION")
    override fun resolveLegacyShoFastDirectory(): File {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return File(moviesDir, PUBLIC_SHOFAST_SUBDIR)
    }

    override suspend fun scanFile(path: String, mimeType: String): Uri? =
        withTimeoutOrNull(MEDIA_SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(path),
                        arrayOf(mimeType),
                    ) { _, uri ->
                        if (cont.isActive) {
                            cont.resume(uri)
                        }
                    }
                } catch (_: Exception) {
                    if (cont.isActive) {
                        cont.resume(null)
                    }
                }
            }
        }

    companion object {
        const val PUBLIC_SHOFAST_SUBDIR = "ShoFast"
        private const val MEDIA_SCAN_TIMEOUT_MS = 2_000L
    }
}

/**
 * Manages the ShoFast two-tier Android video lifecycle (Docs/02 Section 3 & Docs/05 Section 3):
 *
 * 1. **App-Private Staging**: Eagerly downloaded MP4s and local thumbnails live inside
 *    `getExternalFilesDir(DIRECTORY_MOVIES)/staging/sf_{queueId}.mp4` (outside public Gallery).
 * 2. **Just-in-Time (JIT) MediaStore Publish (T-3s before launching Shopee)**:
 *    Inserts into `Movies/ShoFast/sf_{queueId}_{ts}.mp4` with `IS_PENDING = 1 -> 0` so Android
 *    11-14 stamps `DATE_ADDED`/`DATE_MODIFIED` at execution time and guarantees position #1
 *    in Shopee Video's gallery picker.
 * 3. **Cleanup Separation**:
 *    - `[Batal]` auto-reschedule calls [deletePublishedMediaOnly], keeping the staged MP4 intact.
 *    - `completed` upload or item deletion calls [deletePublishedAndStagingFiles], removing
 *      both the public MediaStore entry (via private SharedPreferences URI tracking + fallback
 *      sweep of `Movies/ShoFast/sf_*`) and the app-private staging file.
 *
 * Transient `queueId -> publishedMediaUri` mappings live in private `SharedPreferences`
 * (`MODE_PRIVATE`) to keep Room database schema frozen at `v1`.
 */
@Singleton
class MediaStoreHelper internal constructor(
    private val context: Context,
    private val platform: MediaStorePlatformAdapter,
    private val publishedPrefs: SharedPreferences,
    private val clockEpochMsProvider: () -> Long,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        context = context,
        platform = AndroidMediaStorePlatformAdapter(context),
        publishedPrefs = context.getSharedPreferences(PUBLISHED_MEDIA_PREFS_NAME, Context.MODE_PRIVATE),
        clockEpochMsProvider = { System.currentTimeMillis() },
    )

    fun getStagingVideoDirectory(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val dir = File(base, STAGING_VIDEO_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getStagingThumbnailDirectory(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
        val dir = File(base, STAGING_THUMB_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun resolveStagingVideoFile(queueId: String): File {
        val safeId = validateQueueId(queueId)
        val file = File(getStagingVideoDirectory(), "${FILE_PREFIX}${safeId}.mp4")
        ensureContainedInDirectory(file, getStagingVideoDirectory())
        return file
    }

    fun resolveStagingPartFile(queueId: String): File {
        val safeId = validateQueueId(queueId)
        val file = File(getStagingVideoDirectory(), "${FILE_PREFIX}${safeId}.mp4.part")
        ensureContainedInDirectory(file, getStagingVideoDirectory())
        return file
    }

    fun resolveStagingThumbnailFile(queueId: String, extension: String = "webp"): File {
        val safeId = validateQueueId(queueId)
        val safeExt = extension.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
            .takeIf { it in ALLOWED_THUMB_EXTENSIONS } ?: "webp"
        val file = File(getStagingThumbnailDirectory(), "${FILE_PREFIX}${safeId}.$safeExt")
        ensureContainedInDirectory(file, getStagingThumbnailDirectory())
        return file
    }

    fun isInsideAppSandbox(file: File): Boolean {
        val target = try {
            file.canonicalFile
        } catch (_: IOException) {
            return false
        }
        return allowedSandboxRoots().any { root ->
            target.path.startsWith(root.path + File.separator) || target == root
        }
    }

    fun getPublishedMediaUri(queueId: String): Uri? {
        val safeId = runCatching { validateQueueId(queueId) }.getOrNull() ?: return null
        val raw = publishedPrefs.getString(prefKeyFor(safeId), null)?.trim()
        return raw?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }
    }

    fun getAllTrackedPublishedMedia(): Map<String, Uri> {
        val out = LinkedHashMap<String, Uri>()
        for ((key, value) in publishedPrefs.all) {
            if (!key.startsWith(PREF_KEY_PREFIX)) continue
            val rawUri = value as? String ?: continue
            val queueId = key.removePrefix(PREF_KEY_PREFIX)
            if (queueId.isNotEmpty() && rawUri.isNotBlank()) {
                out[queueId] = Uri.parse(rawUri)
            }
        }
        return out
    }

    /**
     * Publishes a verified app-private staged MP4 into public `Movies/ShoFast/` using
     * `IS_PENDING = 1 -> 0` (Android 10+) or legacy MediaScanner (Android 8-9), waits
     * [settleDelayMs] (default 3 seconds) so Shopee Video's Gallery indexes it at position #1,
     * and persists `queueId -> publishedMediaUri` in private SharedPreferences.
     */
    suspend fun publishJustInTimeToMediaStore(
        queueId: String,
        stagingFile: File,
        settleDelayMs: Long = DEFAULT_JIT_SETTLE_DELAY_MS,
    ): PublishedMediaResult = withContext(Dispatchers.IO) {
        val safeId = validateQueueId(queueId)
        require(isInsideAppSandbox(stagingFile)) {
            "File staging berada di luar sandbox aplikasi."
        }
        require(stagingFile.exists() && stagingFile.isFile && stagingFile.length() > 0L) {
            "File staging video tidak ditemukan atau kosong."
        }

        // Remove any stale previously published copy for this queue item before re-publishing
        deletePublishedMediaOnly(safeId)

        val nowMs = clockEpochMsProvider()
        val nowSec = nowMs / 1_000L
        val displayName = "${FILE_PREFIX}${safeId}_${nowMs}.mp4"

        val result = if (platform.sdkInt >= Build.VERSION_CODES.Q) {
            publishScopedMediaStoreApi29Plus(
                safeQueueId = safeId,
                stagingFile = stagingFile,
                displayName = displayName,
                nowSec = nowSec,
            )
        } else {
            publishLegacyExternalApi26To28(
                safeQueueId = safeId,
                stagingFile = stagingFile,
                displayName = displayName,
                nowSec = nowSec,
            )
        }

        savePublishedMediaUri(safeId, result.mediaUri)

        if (settleDelayMs > 0L) {
            delay(settleDelayMs)
        }

        result
    }

    private suspend fun publishScopedMediaStoreApi29Plus(
        safeQueueId: String,
        stagingFile: File,
        displayName: String,
        nowSec: Long,
    ): PublishedMediaResult {
        val pendingValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, MIME_TYPE_MP4)
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/${AndroidMediaStorePlatformAdapter.PUBLIC_SHOFAST_SUBDIR}",
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
            put(MediaStore.Video.Media.DATE_ADDED, nowSec)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
        }

        val insertedUri = platform.insertPendingVideo(pendingValues)
            ?: throw IOException("Gagal membuat entri MediaStore IS_PENDING untuk $safeQueueId.")

        var bytesWritten = 0L
        try {
            val outputStream = platform.openOutputStream(insertedUri)
                ?: throw IOException("Gagal membuka OutputStream MediaStore untuk $insertedUri.")

            outputStream.use { out ->
                FileInputStream(stagingFile).use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        bytesWritten += read
                    }
                    out.flush()
                }
            }

            if (bytesWritten <= 0L) {
                throw IOException("Tidak ada byte yang tersalin ke MediaStore.")
            }

            val finalizeSec = clockEpochMsProvider() / 1_000L
            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DATE_MODIFIED, finalizeSec)
            }
            platform.updateVideo(insertedUri, publishValues)

            // Best-effort MediaScanner nudge when a direct file path exists
            val publicLegacyCandidate = File(platform.resolveLegacyShoFastDirectory(), displayName)
            if (publicLegacyCandidate.exists()) {
                platform.scanFile(publicLegacyCandidate.absolutePath, MIME_TYPE_MP4)
            }

            return PublishedMediaResult(
                queueId = safeQueueId,
                mediaUri = insertedUri,
                displayName = displayName,
                bytesWritten = bytesWritten,
                publishedAtEpochSeconds = finalizeSec,
            )
        } catch (ex: Throwable) {
            // Rollback orphan IS_PENDING entry on any failure or cancellation
            runCatching { platform.deleteUri(insertedUri) }
            throw ex
        }
    }

    private suspend fun publishLegacyExternalApi26To28(
        safeQueueId: String,
        stagingFile: File,
        displayName: String,
        nowSec: Long,
    ): PublishedMediaResult {
        val publicDir = platform.resolveLegacyShoFastDirectory()
        if (!publicDir.exists() && !publicDir.mkdirs()) {
            throw IOException("Gagal membuat direktori publik ${publicDir.absolutePath}.")
        }
        val destFile = File(publicDir, displayName)
        ensureContainedInDirectory(destFile, publicDir)

        var bytesWritten = 0L
        try {
            destFile.outputStream().use { out ->
                FileInputStream(stagingFile).use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        bytesWritten += read
                    }
                    out.flush()
                }
            }
            destFile.setLastModified(clockEpochMsProvider())
            val scannedUri = platform.scanFile(destFile.absolutePath, MIME_TYPE_MP4)
                ?: Uri.fromFile(destFile)
            return PublishedMediaResult(
                queueId = safeQueueId,
                mediaUri = scannedUri,
                displayName = displayName,
                bytesWritten = bytesWritten,
                publishedAtEpochSeconds = nowSec,
            )
        } catch (ex: Throwable) {
            runCatching { if (destFile.exists()) destFile.delete() }
            throw ex
        }
    }

    /**
     * Removes ONLY the public MediaStore published copy for [queueId] while strictly
     * preserving the app-private staging MP4 (used on Overlay `[Batal]` auto-reschedule).
     */
    fun deletePublishedMediaOnly(queueId: String): Boolean {
        val safeId = runCatching { validateQueueId(queueId) }.getOrNull() ?: return false
        var deleted = false

        val trackedUri = getPublishedMediaUri(safeId)
        if (trackedUri != null) {
            deleted = deleteMediaUriOrFile(trackedUri) || deleted
            clearPublishedMediaUri(safeId)
        }

        // Fallback sweep for any Movies/ShoFast/sf_{queueId}_* entries if prefs missed one
        val fallbackCount = sweepPublishedEntriesForQueue(safeId)
        return deleted || fallbackCount > 0
    }

    /**
     * Deletes both the public MediaStore published entry AND the app-private staging MP4
     * (used after `completed` upload or permanent item deletion).
     */
    fun deletePublishedAndStagingFiles(
        queueId: String,
        localFilePath: String? = null,
        localThumbnailPath: String? = null,
        deleteThumbnail: Boolean = false,
    ): MediaCleanupResult {
        val safeId = runCatching { validateQueueId(queueId) }.getOrNull()

        var trackedDeleted = false
        var fallbackCount = 0
        if (safeId != null) {
            val trackedUri = getPublishedMediaUri(safeId)
            if (trackedUri != null) {
                trackedDeleted = deleteMediaUriOrFile(trackedUri)
                clearPublishedMediaUri(safeId)
            }
            fallbackCount = sweepPublishedEntriesForQueue(safeId)
        }

        var stagingDeleted = false
        var partDeleted = false
        if (safeId != null) {
            stagingDeleted = deleteIfWithinSandbox(resolveStagingVideoFile(safeId)) || stagingDeleted
            partDeleted = deleteIfWithinSandbox(resolveStagingPartFile(safeId)) || partDeleted
        }
        if (!localFilePath.isNullOrBlank()) {
            stagingDeleted = deleteIfWithinSandbox(File(localFilePath)) || stagingDeleted
        }

        var thumbDeleted = false
        if (deleteThumbnail) {
            if (!localThumbnailPath.isNullOrBlank()) {
                thumbDeleted = deleteIfWithinSandbox(File(localThumbnailPath)) || thumbDeleted
            }
            if (safeId != null) {
                for (ext in ALLOWED_THUMB_EXTENSIONS) {
                    val canonicalThumb = resolveStagingThumbnailFile(safeId, ext)
                    thumbDeleted = deleteIfWithinSandbox(canonicalThumb) || thumbDeleted
                }
            }
        }

        return MediaCleanupResult(
            publishedMediaDeleted = trackedDeleted || fallbackCount > 0,
            fallbackPublishedDeletedCount = fallbackCount,
            stagingVideoDeleted = stagingDeleted,
            stagingPartDeleted = partDeleted,
            thumbnailDeleted = thumbDeleted,
        )
    }

    /**
     * Deletes only app-private staging files (video + `.part` + optional thumbnail) without
     * touching unrelated public media (used when replacing a video URL in Edit Mode).
     */
    fun deleteStagingFilesOnly(
        queueId: String,
        localFilePath: String? = null,
        localThumbnailPath: String? = null,
        deleteThumbnail: Boolean = true,
    ): Boolean {
        var anyDeleted = false
        val safeId = runCatching { validateQueueId(queueId) }.getOrNull()
        if (safeId != null) {
            anyDeleted = deleteIfWithinSandbox(resolveStagingVideoFile(safeId)) || anyDeleted
            anyDeleted = deleteIfWithinSandbox(resolveStagingPartFile(safeId)) || anyDeleted
        }
        if (!localFilePath.isNullOrBlank()) {
            anyDeleted = deleteIfWithinSandbox(File(localFilePath)) || anyDeleted
        }
        if (deleteThumbnail) {
            if (!localThumbnailPath.isNullOrBlank()) {
                anyDeleted = deleteIfWithinSandbox(File(localThumbnailPath)) || anyDeleted
            }
            if (safeId != null) {
                for (ext in ALLOWED_THUMB_EXTENSIONS) {
                    anyDeleted = deleteIfWithinSandbox(resolveStagingThumbnailFile(safeId, ext)) || anyDeleted
                }
            }
        }
        return anyDeleted
    }

    /**
     * Fallback orphan sweep across `Movies/ShoFast/sf_*` and tracked prefs entries.
     * Deletes any published public ShoFast video whose queue ID is NOT in [activeQueueIds].
     */
    fun sweepOrphanedPublishedShoFastMedia(activeQueueIds: Set<String> = emptySet()): Int {
        var removedCount = 0

        for ((queueId, uri) in getAllTrackedPublishedMedia()) {
            if (queueId in activeQueueIds) continue
            if (deleteMediaUriOrFile(uri)) {
                removedCount++
            }
            clearPublishedMediaUri(queueId)
        }

        val mediaStoreMatches = platform.queryShoFastPublishedUris(FILE_PREFIX)
        for ((uri, displayName) in mediaStoreMatches) {
            val extractedQueueId = extractQueueIdFromPublishedName(displayName)
            if (extractedQueueId != null && extractedQueueId in activeQueueIds) continue
            if (platform.deleteUri(uri) > 0) {
                removedCount++
            }
            if (extractedQueueId != null) {
                clearPublishedMediaUri(extractedQueueId)
            }
        }

        if (platform.sdkInt < Build.VERSION_CODES.Q) {
            val legacyDir = platform.resolveLegacyShoFastDirectory()
            legacyDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(FILE_PREFIX) && file.name.endsWith(".mp4")) {
                    val extractedQueueId = extractQueueIdFromPublishedName(file.name)
                    if (extractedQueueId == null || extractedQueueId !in activeQueueIds) {
                        if (runCatching { file.delete() }.getOrDefault(false)) {
                            removedCount++
                        }
                    }
                }
            }
        }

        return removedCount
    }

    /**
     * Sweeps orphaned app-private staging MP4, `.part`, and thumbnail files whose queue ID is
     * NOT in [retainQueueIds] (e.g., items deleted, cancelled, completed, or reassigned remotely).
     */
    fun sweepOrphanedStagingFiles(retainQueueIds: Set<String>): Int {
        var removedCount = 0

        val stagingDir = getStagingVideoDirectory()
        stagingDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val extractedId = extractQueueIdFromStagingVideoName(file.name) ?: return@forEach
            if (extractedId !in retainQueueIds && deleteIfWithinSandbox(file)) {
                removedCount++
            }
        }

        val thumbDir = getStagingThumbnailDirectory()
        thumbDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val extractedId = extractQueueIdFromStagingThumbName(file.name) ?: return@forEach
            if (extractedId !in retainQueueIds && deleteIfWithinSandbox(file)) {
                removedCount++
            }
        }

        return removedCount
    }

    fun computeSha256Hex(file: File): String {
        require(file.exists() && file.isFile) { "File untuk verifikasi SHA-256 tidak ditemukan." }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    fun verifySha256(file: File, expectedSha256Hex: String): Boolean {
        val normalizedExpected = expectedSha256Hex.trim().lowercase()
        if (!SHA256_HEX_REGEX.matches(normalizedExpected)) return false
        if (!file.exists() || !file.isFile) return false
        val actual = runCatching { computeSha256Hex(file) }.getOrNull() ?: return false
        return MessageDigest.isEqual(
            actual.toByteArray(StandardCharsets.UTF_8),
            normalizedExpected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun sweepPublishedEntriesForQueue(safeQueueId: String): Int {
        val displayNamePrefix = "${FILE_PREFIX}${safeQueueId}_"
        var count = 0
        for ((uri, displayName) in platform.queryShoFastPublishedUris(displayNamePrefix)) {
            if (extractQueueIdFromPublishedName(displayName) != safeQueueId) continue
            if (platform.deleteUri(uri) > 0) {
                count++
            }
        }
        if (platform.sdkInt < Build.VERSION_CODES.Q) {
            val legacyDir = platform.resolveLegacyShoFastDirectory()
            legacyDir.listFiles()?.forEach { file ->
                if (file.isFile &&
                    extractQueueIdFromPublishedName(file.name) == safeQueueId
                ) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        count++
                    }
                }
            }
        }
        return count
    }

    private fun deleteMediaUriOrFile(uri: Uri): Boolean {
        return when (uri.scheme?.lowercase()) {
            "file" -> {
                val path = uri.path ?: return false
                val file = File(path)
                val legacyDir = runCatching { platform.resolveLegacyShoFastDirectory().canonicalFile }.getOrNull()
                val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
                val allowed = legacyDir != null &&
                    canonical.path.startsWith(legacyDir.path + File.separator) &&
                    canonical.name.startsWith(FILE_PREFIX)
                if (allowed && canonical.exists() && canonical.isFile) {
                    canonical.delete()
                } else {
                    false
                }
            }

            else -> platform.deleteUri(uri) > 0
        }
    }

    private fun deleteIfWithinSandbox(file: File): Boolean {
        if (!isInsideAppSandbox(file)) return false
        return runCatching {
            if (file.exists() && file.isFile) file.delete() else false
        }.getOrDefault(false)
    }

    private fun savePublishedMediaUri(queueId: String, uri: Uri) {
        publishedPrefs.edit().putString(prefKeyFor(queueId), uri.toString()).apply()
    }

    private fun clearPublishedMediaUri(queueId: String) {
        publishedPrefs.edit().remove(prefKeyFor(queueId)).apply()
    }

    private fun prefKeyFor(queueId: String): String = "$PREF_KEY_PREFIX$queueId"

    private fun allowedSandboxRoots(): List<File> = buildList {
        runCatching { context.filesDir?.canonicalFile }.getOrNull()?.let { add(it) }
        runCatching { context.cacheDir?.canonicalFile }.getOrNull()?.let { add(it) }
        runCatching { context.getExternalFilesDir(null)?.canonicalFile }.getOrNull()?.let { add(it) }
        runCatching { context.externalCacheDir?.canonicalFile }.getOrNull()?.let { add(it) }
    }

    private fun ensureContainedInDirectory(file: File, expectedParentDir: File) {
        val canonicalParent = expectedParentDir.canonicalFile
        val canonicalTarget = file.canonicalFile
        require(canonicalTarget.path.startsWith(canonicalParent.path + File.separator)) {
            "Path file melanggar batas direktori sandbox."
        }
    }

    companion object {
        const val PUBLISHED_MEDIA_PREFS_NAME = "shofast_published_media_prefs"
        const val DEFAULT_JIT_SETTLE_DELAY_MS = 3_000L
        const val FILE_PREFIX = "sf_"
        const val STAGING_VIDEO_SUBDIR = "staging"
        const val STAGING_THUMB_SUBDIR = "thumbs"
        private const val PREF_KEY_PREFIX = "published_uri_"
        private const val MIME_TYPE_MP4 = "video/mp4"
        private const val COPY_BUFFER_BYTES = 64 * 1024

        private val SAFE_QUEUE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,80}$")
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val ALLOWED_THUMB_EXTENSIONS = setOf("webp", "jpg", "jpeg", "png")

        fun validateQueueId(queueId: String): String {
            val trimmed = queueId.trim()
            require(SAFE_QUEUE_ID_REGEX.matches(trimmed)) {
                "Queue ID tidak valid untuk path file."
            }
            return trimmed
        }

        /**
         * Parses `sf_{queueId}_{epochMs}.mp4` -> `queueId` (safe even if `queueId` contains `_`).
         */
        internal fun extractQueueIdFromPublishedName(displayName: String): String? {
            if (!displayName.startsWith(FILE_PREFIX) || !displayName.endsWith(".mp4")) return null
            val body = displayName.removePrefix(FILE_PREFIX).removeSuffix(".mp4")
            val lastUnderscore = body.lastIndexOf('_')
            if (lastUnderscore <= 0) return null
            val tsSuffix = body.substring(lastUnderscore + 1)
            if (tsSuffix.isEmpty() || !tsSuffix.all { it.isDigit() }) return null
            val candidateId = body.substring(0, lastUnderscore)
            return candidateId.takeIf { SAFE_QUEUE_ID_REGEX.matches(it) }
        }

        internal fun extractQueueIdFromStagingVideoName(fileName: String): String? {
            if (!fileName.startsWith(FILE_PREFIX)) return null
            val candidateId = when {
                fileName.endsWith(".mp4.part") -> fileName.removePrefix(FILE_PREFIX).removeSuffix(".mp4.part")
                fileName.endsWith(".mp4") -> fileName.removePrefix(FILE_PREFIX).removeSuffix(".mp4")
                else -> return null
            }
            return candidateId.takeIf { SAFE_QUEUE_ID_REGEX.matches(it) }
        }

        internal fun extractQueueIdFromStagingThumbName(fileName: String): String? {
            if (!fileName.startsWith(FILE_PREFIX)) return null
            val withoutPrefix = fileName.removePrefix(FILE_PREFIX)
            val candidateId = when {
                withoutPrefix.endsWith(".thumb.part") -> withoutPrefix.removeSuffix(".thumb.part")
                else -> {
                    val dotIdx = withoutPrefix.lastIndexOf('.')
                    if (dotIdx <= 0) return null
                    val ext = withoutPrefix.substring(dotIdx + 1).lowercase()
                    if (ext !in ALLOWED_THUMB_EXTENSIONS) return null
                    withoutPrefix.substring(0, dotIdx)
                }
            }
            return candidateId.takeIf { SAFE_QUEUE_ID_REGEX.matches(it) }
        }
    }
}
