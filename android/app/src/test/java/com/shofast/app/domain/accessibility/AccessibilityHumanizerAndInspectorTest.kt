package com.shofast.app.domain.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityEvent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.R
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.DebugInspectorTriggerResult
import com.shofast.app.service.ShoFastAccessibilityService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilityHumanizerAndInspectorTest {

    private class MapBackend : EncryptedKeyValueBackend {
        val data = mutableMapOf<String, String>()
        override fun getRaw(key: String): String? = data[key]
        override fun putRaw(key: String, value: String) {
            data[key] = value
        }

        override fun removeRaw(key: String) {
            data.remove(key)
        }

        override fun clearAll() {
            data.clear()
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var repository: ShoFastRepository

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Before
    fun setUp() {
        ShoFastAccessibilityService.resetForTest()
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_acc_test_token_0123456789abcdef",
            deviceId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )

        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        val mockHttp = HttpClient(MockEngine) {
            engine { addHandler { respond("{}", HttpStatusCode.ServiceUnavailable) } }
        }
        repository = ShoFastRepository(
            apiClient = ShoFastApiClient(mockHttp, prefs, ServerUrlValidator()),
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )
    }

    @After
    fun tearDown() {
        ShoFastAccessibilityService.resetForTest()
        db.close()
    }

    @Test
    fun humanizerEnforcesDelayBoundsJitterClampingAndGestureDurationRange() = runBlocking {
        val recordedDelays = mutableListOf<Long>()
        val humanizer = Humanizer(
            random = SecureRandom(),
            delayer = { ms -> recordedDelays.add(ms) },
        )

        repeat(200) {
            val ms = humanizer.humanDelay()
            assertTrue(
                "Human delay must stay within 1800..4200ms, got $ms",
                ms in Humanizer.DEFAULT_MIN_DELAY_MS..Humanizer.DEFAULT_MAX_DELAY_MS,
            )
            val duration = humanizer.computeGestureDurationMs()
            assertTrue(
                "Gesture duration must stay within 65..120ms, got $duration",
                duration in Humanizer.MIN_GESTURE_DURATION_MS..Humanizer.MAX_GESTURE_DURATION_MS,
            )
        }
        assertTrue(
            "Human delays must be randomized (not static)",
            recordedDelays.toSet().size > 20,
        )

        val normalBounds = NodeBounds(left = 100, top = 200, right = 300, bottom = 280)
        repeat(100) {
            val (x, y) = humanizer.computeJitteredTapPoint(normalBounds)
            assertTrue("x=$x must be within ±12px of center 200", x in 188f..212f)
            assertTrue("y=$y must be within ±12px of center 240", y in 228f..252f)
        }

        // Tiny bounds must clamp safely without throwing IllegalArgumentException
        val tinyBounds = NodeBounds(left = 50, top = 60, right = 52, bottom = 62)
        val (tx, ty) = humanizer.computeJitteredTapPoint(tinyBounds)
        assertEquals(51f, tx, 0.01f)
        assertEquals(61f, ty, 0.01f)
    }

    @Test
    fun nodeFinderResolvesIndonesianAndEnglishSelectorsIgnoresOwnHudAndBlocksCommissionUi() {
        val tree = UiNodeSnapshot(
            nodePath = "0",
            className = "android.widget.FrameLayout",
            children = listOf(
                // Own ShoFast Mini HUD must ALWAYS be ignored even if it has matching text
                UiNodeSnapshot(
                    nodePath = "0.0",
                    packageName = "com.shofast.app",
                    className = "android.widget.TextView",
                    text = "Posting",
                    isClickable = true,
                    bounds = NodeBounds(300, 32, 700, 100),
                ),
                // Clickable container with non-clickable Indonesian TextView child
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.widget.LinearLayout",
                    isClickable = true,
                    bounds = NodeBounds(400, 2100, 600, 2240),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.1.0",
                            className = "android.widget.TextView",
                            text = "Live & Video",
                            isClickable = false,
                            bounds = NodeBounds(420, 2140, 580, 2200),
                        ),
                    ),
                ),
                // Commission report node must NEVER be matched (Anti-Bot Rule #2)
                UiNodeSnapshot(
                    nodePath = "0.2",
                    className = "android.widget.Button",
                    text = "Laporan Komisi Affiliate",
                    isClickable = true,
                    bounds = NodeBounds(50, 500, 500, 600),
                ),
                // Real Shopee post button (English fallback)
                UiNodeSnapshot(
                    nodePath = "0.3",
                    className = "android.widget.Button",
                    text = "Post",
                    viewIdResourceName = "com.shopee.id:id/btn_post",
                    isClickable = true,
                    bounds = NodeBounds(700, 2000, 1020, 2120),
                ),
            ),
        )

        val videoTab = NodeFinder.findFirst(tree, ShopeeSelectorRegistry.HOME_VIDEO_TAB)
        assertNotNull(videoTab)
        assertEquals("0.1.0", videoTab!!.matchedNode.nodePath)
        assertEquals("Clickable parent must be resolved as actionTarget", "0.1", videoTab.actionTarget.nodePath)

        val postBtn = NodeFinder.findFirst(tree, ShopeeSelectorRegistry.FINAL_POST_BUTTON)
        assertNotNull(postBtn)
        assertEquals("Own ShoFast HUD must be ignored; Shopee Post button must be selected", "0.3", postBtn!!.actionTarget.nodePath)

        val forbidden = NodeFinder.findFirst(
            tree,
            NodeSelectorSpec(textOrDescCandidates = listOf("Laporan Komisi", "Komisi Affiliate")),
        )
        assertNull("Forbidden Affiliate Commission Report UI must never be matched", forbidden)
    }

    @Test
    fun nodeTreeDumperRedactsAllPiiPasswordsLongDigitsAndCapsStrictlyAt4Kb() {
        val sensitiveTree = UiNodeSnapshot(
            nodePath = "0",
            className = "android.widget.LinearLayout",
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.widget.TextView",
                    text = "Saldo ShopeePay Rp 4.850.000",
                ),
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.widget.TextView",
                    text = "Email: owner.a53@example.com HP: +6281234567890 OTP: 9482716",
                ),
                UiNodeSnapshot(
                    nodePath = "0.2",
                    className = "android.widget.EditText",
                    text = "MySuperSecretPin123!",
                    isPassword = true,
                ),
                // Own ShoFast overlay must not leak into Shopee dump
                UiNodeSnapshot(
                    nodePath = "0.3",
                    packageName = "com.shofast.app",
                    className = "android.widget.TextView",
                    text = "ShoFast HUD Internal",
                ),
            ),
        )

        val dump = NodeFinder.dumpRedactedNodeTree(sensitiveTree)
        assertFalse(dump.contains("4.850.000"))
        assertFalse(dump.contains("owner.a53@example.com"))
        assertFalse(dump.contains("6281234567890"))
        assertFalse(dump.contains("9482716"))
        assertFalse(dump.contains("MySuperSecretPin123!"))
        assertFalse(dump.contains("ShoFast HUD Internal"))
        assertTrue(dump.contains("[REDACTED_AMOUNT]"))
        assertTrue(dump.contains("[REDACTED_EMAIL]"))
        assertTrue(dump.contains("[REDACTED_PHONE]"))
        assertTrue(dump.contains("[REDACTED_DIGITS]"))
        assertTrue(dump.contains("[REDACTED_PASSWORD]"))

        // Giant multi-byte tree must strictly cap <= 4096 UTF-8 bytes
        val hugeChildren = (0 until 250).map { idx ->
            UiNodeSnapshot(
                nodePath = "0.$idx",
                className = "android.widget.TextView",
                text = "Produk 🔥 Racun Shopee Unggulan #$idx — deskripsi panjang sekali untuk pengujian batas 4KB",
                bounds = NodeBounds(0, idx * 40, 1080, (idx + 1) * 40),
            )
        }
        val hugeDump = NodeFinder.dumpRedactedNodeTree(UiNodeSnapshot(nodePath = "0", children = hugeChildren))
        val byteLen = hugeDump.toByteArray(Charsets.UTF_8).size
        assertTrue("Node dump must be <= 4096 UTF-8 bytes, got $byteLen", byteLen <= 4096)
        assertTrue("Truncated dump should end with truncation marker", hugeDump.endsWith("[TRUNCATED]"))
        assertEquals(hugeDump, LogRedactor.truncateUtf8Bytes(hugeDump, 4096))
    }

    @Test
    fun accessibilityServiceManifestAndDualDebugNodeInspectorWorkAndGateReleaseBuilds() = runBlocking {
        // 1. Verify manifest registration & BIND_ACCESSIBILITY_SERVICE permission
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SERVICES.toLong()),
        )
        val serviceInfo = pkgInfo.services?.firstOrNull {
            it.name == ShoFastAccessibilityService::class.java.name
        }
        assertNotNull("ShoFastAccessibilityService must be registered in AndroidManifest", serviceInfo)
        assertTrue(
            "ShoFastAccessibilityService must have exported=true (protected by BIND_ACCESSIBILITY_SERVICE)",
            serviceInfo!!.exported,
        )
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
        assertEquals("ShoFast Autopilot", serviceInfo.loadLabel(pm).toString())

        // Verify AccessibilityManagerService discovery via intent-filter & meta-data config
        @Suppress("DEPRECATION")
        val resolvedServices = pm.queryIntentServices(
            Intent("android.accessibilityservice.AccessibilityService").setPackage(context.packageName),
            PackageManager.GET_META_DATA,
        )
        val matchedResolve = resolvedServices.firstOrNull {
            it.serviceInfo?.name == ShoFastAccessibilityService::class.java.name
        }
        assertNotNull(
            "ShoFastAccessibilityService must be discoverable via AccessibilityService intent-filter",
            matchedResolve,
        )
        assertEquals(
            "AccessibilityService meta-data must reference accessibility_service_config.xml",
            R.xml.accessibility_service_config,
            matchedResolve!!.serviceInfo.metaData?.getInt("android.accessibilityservice"),
        )

        // 2. Verify release gating rejects inspector trigger
        val service = Robolectric.buildService(ShoFastAccessibilityService::class.java).create().get().apply {
            repositoryOverride = this@AccessibilityHumanizerAndInspectorTest.repository
        }
        service.isDebugBuildOverride = false
        assertEquals(
            DebugInspectorTriggerResult.NotDebugBuild,
            service.triggerDebugNodeInspector("release_attempt"),
        )

        // 3. Verify debug build armed capture -> next Shopee event persists redacted dump to automation_logs
        service.isDebugBuildOverride = true
        var currentTree: UiNodeSnapshot? = null
        service.rootSnapshotProviderOverride = { currentTree }

        // Trigger while Shopee is NOT open -> arms one-shot capture
        val armedResult = service.triggerDebugNodeInspector("permission_dialog_debug_btn")
        assertEquals(DebugInspectorTriggerResult.ArmedForNextShopeeScreen, armedResult)

        // Simulate user switching to Shopee Video
        currentTree = UiNodeSnapshot(
            nodePath = "0",
            packageName = ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME,
            className = "android.widget.FrameLayout",
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.widget.TextView",
                    text = "Tambah Produk • Saldo Rp 750.000",
                    isClickable = true,
                ),
            ),
        )
        val shopeeEvent = AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME
        }
        assertEquals(ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME, shopeeEvent.packageName?.toString())
        service.onAccessibilityEvent(shopeeEvent)

        // Deterministically join the Room write job (no flaky polling timeout)
        assertNotNull("lastInspectorPersistJob must be launched on Shopee event", service.lastInspectorPersistJob)
        service.lastInspectorPersistJob?.join()
        assertNull("Persist job threw: ${service.lastInspectorError}", service.lastInspectorError)
        val inspectorLog = db.logDao().observeRecentLogs(10).first()
            .firstOrNull { it.stepName == ShoFastAccessibilityService.STEP_LIVE_NODE_INSPECTOR }
        assertNotNull("Armed Live Node Inspector must save redacted dump to automation_logs", inspectorLog)
        val savedDump = inspectorLog!!.debugNodeDump.orEmpty()
        assertTrue(savedDump.contains("Tambah Produk"))
        assertFalse("PII amount must be redacted in persisted dump", savedDump.contains("750.000"))
        assertTrue(savedDump.toByteArray(Charsets.UTF_8).size <= 4096)

        // 4. Verify immediate capture when Shopee is already open
        val immediateResult = service.triggerDebugNodeInspector("adb_broadcast")
        assertTrue(immediateResult is DebugInspectorTriggerResult.CapturedImmediately)
        service.lastInspectorPersistJob?.join()

        // Clean up service
        service.onUnbind(Intent())
        service.onDestroy()
    }
}
