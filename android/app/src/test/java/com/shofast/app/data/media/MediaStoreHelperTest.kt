package com.shofast.app.data.media

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreHelperTest {

    private class FakeMediaStoreEntry(
        val uri: Uri,
        var displayName: String,
        var relativePath: String?,
        var isPending: Int,
        var dateAdded: Long,
        var dateModified: Long,
        val buffer: ByteArrayOutputStream = ByteArrayOutputStream(),
    )

    private class FakePlatformAdapter(
        override val sdkInt: Int = 34,
        private val legacyDir: File,
    ) : MediaStorePlatformAdapter {

        val entries = LinkedHashMap<Uri, FakeMediaStoreEntry>()
        val deletedUris = mutableListOf<Uri>()
        val scannedPaths = mutableListOf<String>()
        var failOnOpenStream: Boolean = false
        var failMidWrite: Boolean = false
        private var nextId = 100L

        override fun insertPendingVideo(values: ContentValues): Uri {
            val id = nextId++
            val uri = Uri.parse("content://media/external_primary/video/media/$id")
            entries[uri] = FakeMediaStoreEntry(
                uri = uri,
                displayName = values.getAsString(MediaStore.Video.Media.DISPLAY_NAME).orEmpty(),
                relativePath = values.getAsString(MediaStore.Video.Media.RELATIVE_PATH),
                isPending = values.getAsInteger(MediaStore.Video.Media.IS_PENDING) ?: 0,
                dateAdded = values.getAsLong(MediaStore.Video.Media.DATE_ADDED) ?: 0L,
                dateModified = values.getAsLong(MediaStore.Video.Media.DATE_MODIFIED) ?: 0L,
            )
            return uri
        }

        override fun openOutputStream(uri: Uri): OutputStream? {
            if (failOnOpenStream) return null
            val entry = entries[uri] ?: return null
            if (failMidWrite) {
                return object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("Simulated disk full during JIT publish")
                    }
                }
            }
            return entry.buffer
        }

        override fun updateVideo(uri: Uri, values: ContentValues): Int {
            val entry = entries[uri] ?: return 0
            values.getAsInteger(MediaStore.Video.Media.IS_PENDING)?.let { entry.isPending = it }
            values.getAsLong(MediaStore.Video.Media.DATE_MODIFIED)?.let { entry.dateModified = it }
            return 1
        }

        override fun deleteUri(uri: Uri): Int {
            deletedUris.add(uri)
            return if (entries.remove(uri) != null) 1 else 0
        }

        override fun queryShoFastPublishedUris(displayNamePrefix: String): List<Pair<Uri, String>> =
            entries.values
                .filter { it.displayName.startsWith(displayNamePrefix) }
                .map { it.uri to it.displayName }

        override fun resolveLegacyShoFastDirectory(): File = legacyDir

        override suspend fun scanFile(path: String, mimeType: String): Uri {
            scannedPaths.add(path)
            val id = nextId++
            val uri = Uri.parse("content://media/external/video/media/$id")
            val file = File(path)
            entries[uri] = FakeMediaStoreEntry(
                uri = uri,
                displayName = file.name,
                relativePath = "${Environment.DIRECTORY_MOVIES}/ShoFast",
                isPending = 0,
                dateAdded = 0L,
                dateModified = 0L,
            )
            return uri
        }
    }

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var legacyDir: File
    private lateinit var outsideDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_published_media_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        legacyDir = File(context.cacheDir, "fake_public_movies_shofast").apply {
            deleteRecursively()
            mkdirs()
        }
        outsideDir = Files.createTempDirectory("shofast_outside_sandbox").toFile()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        legacyDir.deleteRecursively()
        outsideDir.deleteRecursively()
    }

    private fun buildHelper(
        platform: FakePlatformAdapter,
        clockMs: () -> Long = { 1_765_000_000_000L },
    ): MediaStoreHelper = MediaStoreHelper(
        context = context,
        platform = platform,
        publishedPrefs = prefs,
        clockEpochMsProvider = clockMs,
    )

    @Test
    fun stagingPathsLiveInsideAppSandboxAndRejectPathTraversal() {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val videoFile = helper.resolveStagingVideoFile("q-1234_abc")
        val partFile = helper.resolveStagingPartFile("q-1234_abc")
        val thumbFile = helper.resolveStagingThumbnailFile("q-1234_abc", "webp")

        assertTrue(helper.isInsideAppSandbox(videoFile))
        assertTrue(helper.isInsideAppSandbox(partFile))
        assertTrue(helper.isInsideAppSandbox(thumbFile))
        assertEquals("sf_q-1234_abc.mp4", videoFile.name)
        assertEquals("sf_q-1234_abc.mp4.part", partFile.name)
        assertEquals("sf_q-1234_abc.webp", thumbFile.name)

        val invalidIds = listOf("", "  ", "../etc/passwd", "a/b", "a\\b", "id with spaces", "q..1")
        for (badId in invalidIds) {
            var threw = false
            try {
                helper.resolveStagingVideoFile(badId)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for '$badId'", threw)
        }
    }

    @Test
    fun jitPublishApi34TransitionsIsPendingOneToZeroAndTracksUriInPrefs() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        var nowMs = 1_765_000_100_000L
        val helper = buildHelper(platform) {
            val current = nowMs
            nowMs += 2_000L
            current
        }

        val queueId = "queue-uuid-001"
        val payload = "FAKE_MP4_BINARY_PAYLOAD_1234567890".toByteArray()
        val stagingFile = helper.resolveStagingVideoFile(queueId).apply {
            writeBytes(payload)
        }

        val published = helper.publishJustInTimeToMediaStore(
            queueId = queueId,
            stagingFile = stagingFile,
            settleDelayMs = 0L,
        )

        assertEquals(queueId, published.queueId)
        assertEquals(payload.size.toLong(), published.bytesWritten)
        assertTrue(published.displayName.startsWith("sf_queue-uuid-001_"))
        assertTrue(published.displayName.endsWith(".mp4"))

        val entry = platform.entries[published.mediaUri]
        assertNotNull(entry)
        assertEquals(0, entry!!.isPending)
        assertEquals("${Environment.DIRECTORY_MOVIES}/ShoFast", entry.relativePath)
        assertArrayEquals(payload, entry.buffer.toByteArray())
        assertTrue(entry.dateModified >= entry.dateAdded)
        assertEquals(published.mediaUri, helper.getPublishedMediaUri(queueId))
    }

    @Test
    fun jitPublishRollsBackPendingEntryWhenStreamWriteFails() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir).apply {
            failMidWrite = true
        }
        val helper = buildHelper(platform)

        val queueId = "queue-fail-001"
        val stagingFile = helper.resolveStagingVideoFile(queueId).apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        var threw = false
        try {
            helper.publishJustInTimeToMediaStore(
                queueId = queueId,
                stagingFile = stagingFile,
                settleDelayMs = 0L,
            )
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertTrue("Pending MediaStore entry must be deleted on error", platform.entries.isEmpty())
        assertEquals(1, platform.deletedUris.size)
        assertNull(helper.getPublishedMediaUri(queueId))
        assertTrue("Staging MP4 must remain intact on publish failure", stagingFile.exists())
    }

    @Test
    fun deletePublishedMediaOnlyPreservesStagedMp4ForOverlayCancel() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val queueId = "queue-cancel-001"
        val stagingFile = helper.resolveStagingVideoFile(queueId).apply {
            writeBytes("STAGED_VIDEO_BYTES".toByteArray())
        }

        val published = helper.publishJustInTimeToMediaStore(
            queueId = queueId,
            stagingFile = stagingFile,
            settleDelayMs = 0L,
        )
        assertNotNull(platform.entries[published.mediaUri])

        val deleted = helper.deletePublishedMediaOnly(queueId)

        assertTrue(deleted)
        assertNull(platform.entries[published.mediaUri])
        assertNull(helper.getPublishedMediaUri(queueId))
        assertTrue("Staging MP4 MUST stay intact after [Batal] reschedule", stagingFile.exists())
    }

    @Test
    fun deletePublishedAndStagingFilesCleansBothIncludingFallbackSweepWhenPrefsMissing() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val queueId = "queue-done-001"
        val stagingFile = helper.resolveStagingVideoFile(queueId).apply {
            writeBytes("COMPLETED_VIDEO_BYTES".toByteArray())
        }
        val partFile = helper.resolveStagingPartFile(queueId).apply {
            writeBytes("LEFTOVER_PART".toByteArray())
        }
        val thumbFile = helper.resolveStagingThumbnailFile(queueId, "webp").apply {
            writeBytes("THUMB_BYTES".toByteArray())
        }

        val published = helper.publishJustInTimeToMediaStore(
            queueId = queueId,
            stagingFile = stagingFile,
            settleDelayMs = 0L,
        )

        // Simulate app restart / lost SharedPreferences entry -> fallback prefix sweep must still delete MediaStore entry
        prefs.edit().clear().commit()
        assertNull(helper.getPublishedMediaUri(queueId))

        val cleanup = helper.deletePublishedAndStagingFiles(
            queueId = queueId,
            localFilePath = stagingFile.absolutePath,
            localThumbnailPath = thumbFile.absolutePath,
            deleteThumbnail = false,
        )

        assertTrue(cleanup.publishedMediaDeleted)
        assertEquals(1, cleanup.fallbackPublishedDeletedCount)
        assertTrue(cleanup.stagingVideoDeleted)
        assertTrue(cleanup.stagingPartDeleted)
        assertFalse(cleanup.thumbnailDeleted)
        assertNull(platform.entries[published.mediaUri])
        assertFalse(stagingFile.exists())
        assertFalse(partFile.exists())
        assertTrue("Thumbnail preserved for completed history card when deleteThumbnail=false", thumbFile.exists())
    }

    @Test
    fun sweepOrphanedPublishedShoFastMediaSkipsActiveQueueItems() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val activeId = "queue_active_1"
        val orphanId = "queue_orphan_2"
        val activeFile = helper.resolveStagingVideoFile(activeId).apply { writeBytes(byteArrayOf(1, 2)) }
        val orphanFile = helper.resolveStagingVideoFile(orphanId).apply { writeBytes(byteArrayOf(3, 4)) }

        val activePublished = helper.publishJustInTimeToMediaStore(activeId, activeFile, settleDelayMs = 0L)
        val orphanPublished = helper.publishJustInTimeToMediaStore(orphanId, orphanFile, settleDelayMs = 0L)

        val swept = helper.sweepOrphanedPublishedShoFastMedia(activeQueueIds = setOf(activeId))

        assertTrue(swept >= 1)
        assertNotNull(platform.entries[activePublished.mediaUri])
        assertEquals(activePublished.mediaUri, helper.getPublishedMediaUri(activeId))
        assertNull(platform.entries[orphanPublished.mediaUri])
        assertNull(helper.getPublishedMediaUri(orphanId))
    }

    @Test
    fun publishRejectsFilesOutsideAppSandbox() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val externalFile = File(outsideDir, "outside.mp4").apply {
            writeBytes("OUTSIDE".toByteArray())
        }
        assertFalse(helper.isInsideAppSandbox(externalFile))

        var threw = false
        try {
            helper.publishJustInTimeToMediaStore("queue-ext", externalFile, settleDelayMs = 0L)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(platform.entries.isEmpty())
    }

    @Test
    fun legacyApi28PublishesToPublicDirectoryScansAndCleansUp() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 28, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val queueId = "queue-api28"
        val stagingFile = helper.resolveStagingVideoFile(queueId).apply {
            writeBytes("LEGACY_MP4_DATA".toByteArray())
        }

        val published = helper.publishJustInTimeToMediaStore(
            queueId = queueId,
            stagingFile = stagingFile,
            settleDelayMs = 0L,
        )

        val publicFile = File(legacyDir, published.displayName)
        assertTrue(publicFile.exists())
        assertEquals(1, platform.scannedPaths.size)
        assertEquals(published.mediaUri, helper.getPublishedMediaUri(queueId))

        val cleanup = helper.deletePublishedAndStagingFiles(queueId = queueId, deleteThumbnail = true)
        assertTrue(cleanup.publishedMediaDeleted)
        assertTrue(cleanup.stagingVideoDeleted)
        assertFalse(publicFile.exists())
        assertFalse(stagingFile.exists())
    }

    @Test
    fun sha256VerificationDetectsMatchAndCorruption() {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val content = "ShoFast deterministic anti-duplicate video bytes".toByteArray()
        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest(content)
            .joinToString("") { "%02x".format(it) }

        val file = helper.resolveStagingVideoFile("queue-sha-1").apply { writeBytes(content) }

        assertEquals(expectedHash, helper.computeSha256Hex(file))
        assertTrue(helper.verifySha256(file, expectedHash))
        assertTrue(helper.verifySha256(file, expectedHash.uppercase()))
        assertFalse(helper.verifySha256(file, "0".repeat(64)))
        assertFalse(helper.verifySha256(file, "not-a-valid-sha256"))
    }

    @Test
    fun extractQueueIdFromPublishedNameHandlesUnderscores() {
        assertEquals(
            "abc_123-def",
            MediaStoreHelper.extractQueueIdFromPublishedName("sf_abc_123-def_1765000100000.mp4"),
        )
        assertNull(MediaStoreHelper.extractQueueIdFromPublishedName("other_123.mp4"))
        assertNull(MediaStoreHelper.extractQueueIdFromPublishedName("sf_missingts.mp4"))
    }

    @Test
    fun deletePublishedMediaOnlyDoesNotDeleteSiblingWithMatchingPrefix() = runTest {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val f1 = helper.resolveStagingVideoFile("q_1").apply { writeBytes("VIDEO_1".toByteArray()) }
        val f2 = helper.resolveStagingVideoFile("q_1_sub").apply { writeBytes("VIDEO_2".toByteArray()) }

        val pub1 = helper.publishJustInTimeToMediaStore("q_1", f1, settleDelayMs = 0L)
        val pub2 = helper.publishJustInTimeToMediaStore("q_1_sub", f2, settleDelayMs = 0L)

        // Clear tracked prefs for q_1 so deletion exercises the MediaStore fallback sweep
        prefs.edit().clear().commit()

        assertTrue(helper.deletePublishedMediaOnly("q_1"))
        assertFalse("q_1 published entry must be deleted", platform.entries.containsKey(pub1.mediaUri))
        assertTrue("Sibling q_1_sub must NOT be deleted by prefix match", platform.entries.containsKey(pub2.mediaUri))
    }

    @Test
    fun sweepOrphanedStagingFilesRemovesDeletedOrCompletedWhileRetainingActiveAndFailed() {
        val platform = FakePlatformAdapter(sdkInt = 34, legacyDir = legacyDir)
        val helper = buildHelper(platform)

        val keepActive = helper.resolveStagingVideoFile("q-keep-active").apply { writeBytes("A".toByteArray()) }
        val keepFailed = helper.resolveStagingVideoFile("q-keep-failed").apply { writeBytes("B".toByteArray()) }
        val keepThumb = helper.resolveStagingThumbnailFile("q-keep-active", "webp").apply { writeBytes("T".toByteArray()) }
        val orphanMp4 = helper.resolveStagingVideoFile("q-orphan-del").apply { writeBytes("C".toByteArray()) }
        val orphanPart = helper.resolveStagingPartFile("q-orphan-del").apply { writeBytes("P".toByteArray()) }
        val orphanThumb = helper.resolveStagingThumbnailFile("q-orphan-del", "webp").apply { writeBytes("O".toByteArray()) }

        val removed = helper.sweepOrphanedStagingFiles(setOf("q-keep-active", "q-keep-failed"))
        assertEquals(3, removed)
        assertTrue(keepActive.exists())
        assertTrue(keepFailed.exists())
        assertTrue(keepThumb.exists())
        assertFalse(orphanMp4.exists())
        assertFalse(orphanPart.exists())
        assertFalse(orphanThumb.exists())
    }
}
