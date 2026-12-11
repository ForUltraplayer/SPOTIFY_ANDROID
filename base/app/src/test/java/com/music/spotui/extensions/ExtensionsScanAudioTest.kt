/**
 * @file ExtensionsScanAudioTest.kt
 * @brief Extensions.scanAudio 직접 통합 테스트(쿨다운 우회, 비활성 강제 재프로브, DISABLED/BELOW_SPOTIFY 제외, 선행 대기 중 취소).
 */
package com.music.spotui.extensions

import android.app.Application
import app.myspoti.extensions.Action
import app.myspoti.extensions.ExtensionPackage
import app.myspoti.extensions.ExtensionRuntime
import app.myspoti.extensions.ExtensionStatus
import app.myspoti.extensions.Host
import app.myspoti.extensions.HttpRequest
import app.myspoti.extensions.HttpResponse
import app.myspoti.extensions.Manifest
import app.myspoti.extensions.MemoryStorage
import app.myspoti.extensions.Outcome
import app.myspoti.extensions.Storage
import app.myspoti.extensions.TrackInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExtensionsScanAudioTest {

    private lateinit var tempDir: File
    private val installedIds = mutableListOf<String>()

    private class FakeHost : Host {
        val store = MemoryStorage()
        val callCounts = ConcurrentHashMap<String, AtomicInteger>()
        override fun http(extensionId: String, request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("content-type" to "application/json"), "{}")
        override fun log(extensionId: String, message: String) {
            if (message.startsWith("called:")) {
                callCounts.computeIfAbsent(extensionId) { AtomicInteger(0) }.incrementAndGet()
            }
        }
        override fun storage(extensionId: String): Storage = store
        override fun setting(extensionId: String, key: String): String? = null
    }

    private fun track(id: String = "track-1") = TrackInfo(
        id = id,
        uri = "spotify:track:$id",
        title = "Test Song",
        artist = "Test Artist",
        artists = listOf("Test Artist"),
        album = "Test Album",
        durationMs = 180_000L,
        isrc = "USRC17607839",
    )

    private fun audioManifest(id: String, name: String) = Manifest(
        id = id,
        name = name,
        version = "1.0",
        author = "test",
        provides = listOf("audio-source"),
    )

    private fun installed(id: String, name: String, enabled: Boolean = true, disabledReason: String? = null) =
        InstalledExtension(
            id = id,
            name = name,
            version = "1.0",
            versionCode = 1,
            author = "test",
            sha256 = "sha-$id",
            granted = setOf(Action.AUDIO_SOURCE.key),
            enabled = enabled,
            disabledReason = disabledReason,
        )

    private fun startRuntime(manifest: Manifest, script: String, host: Host): ExtensionRuntime =
        ExtensionRuntime(manifest, script, host, setOf(Action.AUDIO_SOURCE.key)).also { it.start() }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("ext-scan-test").toFile()
        installedIds.clear()
    }

    @After
    fun tearDown() {
        Extensions.clearScanTestState(installedIds)
        tempDir.deleteRecursively()
    }

    @Test
    fun manualScanBypassesCooldownWhenEnabledAndSkipsWhenDisabled() = runBlocking {
        val host = FakeHost()
        val id = "ext.cooldown"
        installedIds += id
        val manifest = audioManifest(id, "CooldownExt")
        val script = """
            myspoti.provide('audio-source', function (q) {
              myspoti.log('called:audio');
              return { url: 'https://cdn.example.com/song.flac', format: 'flac', bitDepth: 16, sampleRate: 44100 };
            });
        """.trimIndent()
        val rt = startRuntime(manifest, script, host)
        val pkg = ExtensionPackage(manifest, script, null, "sha-$id")
        val reg = Registry(
            extensions = listOf(installed(id, "CooldownExt")),
            priority = mapOf(Action.AUDIO_SOURCE.key to listOf(id, SPOTIFY_SOURCE)),
        )
        Extensions.installScanTestFixture(tempDir, reg, mapOf(id to pkg), mapOf(id to rt))
        Extensions.setScanTestCooldown(id, Outcome.RateLimited(retryAfterMs = 60_000L))

        // With bypassCooldown = false, the cooled-down source is skipped and never invoked.
        val skipped = Extensions.scanAudio(track(), ManualScanOptions(bypassCooldown = false))
        assertNull(skipped.stream)
        assertEquals(UnconnectedReason.COOLDOWN, skipped.summaryReason)
        assertEquals(UnconnectedReason.COOLDOWN, skipped.items.single().reason)
        assertEquals(0, host.callCounts[id]?.get() ?: 0)

        // With default bypassCooldown = true, the cooled-down source is queried and succeeds.
        val bypassed = Extensions.scanAudio(track(), ManualScanOptions(bypassCooldown = true))
        assertNotNull(bypassed.stream)
        assertEquals(id, bypassed.stream!!.providerId)
        assertNull(bypassed.summaryReason)
        assertEquals(ScanStatus.CONNECTED, bypassed.items.single().status)
        assertEquals(1, host.callCounts[id]?.get() ?: 0)
    }

    @Test
    fun manualScanForceReprobesInactiveExtensions() = runBlocking {
        val host = FakeHost()
        val recoveredId = "ext.recovered"
        val stillDownId = "ext.stilldown"
        installedIds += listOf(recoveredId, stillDownId)

        val mRec = audioManifest(recoveredId, "RecoveredExt")
        val sRec = """
            myspoti.provide('status', function () { return { live: true }; });
            myspoti.provide('audio-source', function () {
              myspoti.log('called:audio');
              return { url: 'https://cdn.example.com/recovered.flac', format: 'flac' };
            });
        """.trimIndent()
        val mDown = audioManifest(stillDownId, "StillDownExt")
        val sDown = """
            myspoti.provide('status', function () { return { live: false, detail: 'auth expired' }; });
            myspoti.provide('audio-source', function () {
              myspoti.log('called:audio');
              return { url: 'https://cdn.example.com/down.flac', format: 'flac' };
            });
        """.trimIndent()

        val rtRec = startRuntime(mRec, sRec, host)
        val rtDown = startRuntime(mDown, sDown, host)
        val reg = Registry(
            extensions = listOf(installed(stillDownId, "StillDownExt"), installed(recoveredId, "RecoveredExt")),
            priority = mapOf(Action.AUDIO_SOURCE.key to listOf(stillDownId, recoveredId, SPOTIFY_SOURCE)),
        )
        Extensions.installScanTestFixture(
            tempDir,
            reg,
            mapOf(recoveredId to ExtensionPackage(mRec, sRec, null, "sha-$recoveredId"), stillDownId to ExtensionPackage(mDown, sDown, null, "sha-$stillDownId")),
            mapOf(recoveredId to rtRec, stillDownId to rtDown),
        )
        Extensions.setScanTestStatus(recoveredId, ExtensionStatus(live = false, detail = "previously down"))
        Extensions.setScanTestStatus(stillDownId, ExtensionStatus(live = false, detail = "auth expired"))

        val result = Extensions.scanAudio(track(), ManualScanOptions(reprobeInactive = true))
        assertNotNull(result.stream)
        assertEquals(recoveredId, result.stream!!.providerId)
        assertNull(result.summaryReason)

        val byId = result.items.associateBy { it.extensionId }
        assertEquals(ScanStatus.SKIPPED, byId.getValue(stillDownId).status)
        assertEquals(UnconnectedReason.INACTIVE, byId.getValue(stillDownId).reason)
        assertEquals("auth expired", byId.getValue(stillDownId).detail)
        assertEquals(0, host.callCounts[stillDownId]?.get() ?: 0)

        assertEquals(ScanStatus.CONNECTED, byId.getValue(recoveredId).status)
        assertEquals(1, host.callCounts[recoveredId]?.get() ?: 0)
    }

    @Test
    fun manualScanExcludesDisabledAndBelowSpotifyWithoutQueryingThem() = runBlocking {
        val host = FakeHost()
        val disabledId = "ext.disabled"
        val belowId = "ext.below"
        installedIds += listOf(disabledId, belowId)

        val mDis = audioManifest(disabledId, "DisabledExt")
        val mBelow = audioManifest(belowId, "BelowExt")
        val script = """
            myspoti.provide('audio-source', function () {
              myspoti.log('called:audio');
              return { url: 'https://cdn.example.com/should-not-run.flac', format: 'flac' };
            });
        """.trimIndent()
        val rtDis = startRuntime(mDis, script, host)
        val rtBelow = startRuntime(mBelow, script, host)
        val reg = Registry(
            extensions = listOf(
                installed(disabledId, "DisabledExt", enabled = false, disabledReason = "user off"),
                installed(belowId, "BelowExt", enabled = true),
            ),
            priority = mapOf(Action.AUDIO_SOURCE.key to listOf(disabledId, SPOTIFY_SOURCE, belowId)),
        )
        Extensions.installScanTestFixture(
            tempDir,
            reg,
            mapOf(disabledId to ExtensionPackage(mDis, script, null, "sha-$disabledId"), belowId to ExtensionPackage(mBelow, script, null, "sha-$belowId")),
            mapOf(disabledId to rtDis, belowId to rtBelow),
        )

        val result = Extensions.scanAudio(track())
        assertNull(result.stream)
        assertEquals(UnconnectedReason.BELOW_SPOTIFY, result.summaryReason)
        assertEquals(0, host.callCounts[disabledId]?.get() ?: 0)
        assertEquals(0, host.callCounts[belowId]?.get() ?: 0)

        val byId = result.items.associateBy { it.extensionId }
        assertEquals(ScanStatus.SKIPPED, byId.getValue(disabledId).status)
        assertEquals(UnconnectedReason.DISABLED, byId.getValue(disabledId).reason)
        assertEquals("user off", byId.getValue(disabledId).detail)
        assertEquals(ScanStatus.SKIPPED, byId.getValue(belowId).status)
        assertEquals(UnconnectedReason.BELOW_SPOTIFY, byId.getValue(belowId).reason)
    }

    @Test
    fun cancellingDuringPreWaitRecordsManualScanCancelledNotNoAudioSourceOn() = runBlocking {
        val host = FakeHost()
        val id = "ext.active"
        installedIds += id
        val manifest = audioManifest(id, "ActiveExt")
        val script = """
            myspoti.provide('audio-source', function () {
              myspoti.log('called:audio');
              return null;
            });
        """.trimIndent()
        val rt = startRuntime(manifest, script, host)
        val reg = Registry(
            extensions = listOf(installed(id, "ActiveExt")),
            priority = mapOf(Action.AUDIO_SOURCE.key to listOf(id, SPOTIFY_SOURCE)),
        )
        // Leave audioStarted incomplete so scanAudio suspends in the pre-wait phase.
        Extensions.installScanTestFixture(
            tempDir,
            reg,
            mapOf(id to ExtensionPackage(manifest, script, null, "sha-$id")),
            mapOf(id to rt),
            audioStartedCompleted = false,
        )

        var caughtCancel = false
        val job = launch(Dispatchers.Default) {
            try {
                Extensions.scanAudio(track("track-cancel"))
            } catch (e: CancellationException) {
                caughtCancel = true
                throw e
            }
        }
        // Wait until attempts.start() has recorded the attempt and scanAudio is suspended on audioStarted.await().
        var waited = 0
        while (Extensions.attempts.latestAny("track-cancel") == null && waited < 50) {
            delay(10L)
            waited++
        }
        job.cancel()
        job.join()

        assertTrue("Expected scanAudio coroutine to cancel cleanly", caughtCancel)
        val recorded = Extensions.attempts.latestAny("track-cancel")
        assertNotNull(recorded)
        assertEquals(emptyList<Any>(), recorded!!.asked)
        assertEquals("manual scan cancelled", recorded.fallback)
        assertNull(
            "Cancelled pre-wait scan must not be misclassified as NO_AUDIO_SOURCE_ON",
            ExtensionScan.summaryOf(recorded),
        )
    }
}
