// @file RunnerTest.kt
// @brief Unit tests for Runner's firstInOrderWithin grace policy, scan job eviction, and direct scanAudio behavior.
package app.myspoti.extensions.pc

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.ExtensionPackage
import app.myspoti.extensions.TrackInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class RunnerTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var runner: Runner

    @Before fun setUp() {
        runner = Runner(tmp.newFolder("runner"), "2.3.0", Fetcher { url, _, _, _ -> Fetched(404, null, null, url) }, autoUpdate = false)
        runner.init()
    }

    @After fun tearDown() {
        runner.close()
    }

    @Test fun firstInOrderWithinPrefersHigherWithinGraceAndAdoptsLowerAfterGrace() = runBlocking {
        // 1) Higher finishes inside grace -> higher wins.
        val higherWins = runner.firstInOrderWithin(listOf("first", "second"), graceMs = 300L) { id ->
            if (id == "first") delay(60) else delay(10)
            "ans-$id"
        }
        assertEquals("first" to "ans-first", higherWins)

        // 2) Higher exceeds grace -> lower adopted once grace expires, higher cancelled.
        val higherFinished = AtomicInteger(0)
        val t0 = System.currentTimeMillis()
        val lowerWins = runner.firstInOrderWithin(listOf("slow", "fast"), graceMs = 120L) { id ->
            if (id == "slow") {
                delay(2_000)
                higherFinished.incrementAndGet()
            } else {
                delay(10)
            }
            "ans-$id"
        }
        val elapsed = System.currentTimeMillis() - t0
        assertEquals("fast" to "ans-fast", lowerWins)
        assertTrue("expected grace exit well under 2s, got $elapsed ms", elapsed < 800)
        assertEquals(0, higherFinished.get())

        // 3) Higher returns null immediately -> lower wins without waiting grace.
        val t1 = System.currentTimeMillis()
        val afterNull = runner.firstInOrderWithin(listOf("none", "ok"), graceMs = 1_500L) { id ->
            if (id == "none") null else "ans-ok"
        }
        assertEquals("ok" to "ans-ok", afterNull)
        assertTrue("expected immediate return after null, got ${System.currentTimeMillis() - t1} ms", System.currentTimeMillis() - t1 < 500)

        // 4) All fail -> collects all and returns null.
        val seen = AtomicInteger(0)
        val none = runner.firstInOrderWithin(listOf("a", "b", "c"), graceMs = 100L) {
            seen.incrementAndGet()
            null
        }
        assertNull(none)
        assertEquals(3, seen.get())
    }

    @Test fun finishedScanJobsAreBoundedToSixteenEntries() = runBlocking {
        val zip = ExtensionPackage.pack(File(javaClass.getResource("/ext/flac")!!.toURI()))
        val pkg = ExtensionPackage.read(zip)
        runner.install(zip, pkg, pkg.manifest.asks().map { it.key }.toSet(), "test")

        val ids = (1..20).map { i ->
            val track = TrackInfo(
                id = "trackevict00000000${"%02d".format(i)}",
                uri = "spotify:track:$i",
                title = "Song $i",
                artist = "Artist",
                artists = listOf("Artist"),
                album = "Album",
                durationMs = 200_000L,
            )
            val snap = runner.startScan(track)
            val end = System.currentTimeMillis() + 5_000
            while (runner.scanStatus(snap.scanId)?.status == ScanStatus.RUNNING && System.currentTimeMillis() < end) {
                delay(15)
            }
            assertEquals(ScanStatus.DONE, runner.scanStatus(snap.scanId)?.status)
            snap.scanId
        }

        // Oldest 4 finished scans must be evicted; newest 16 remain accessible.
        ids.take(4).forEach { assertNull("expected old scan $it to be evicted", runner.scanStatus(it)) }
        ids.drop(4).forEach { assertNotNull("expected recent scan $it to remain", runner.scanStatus(it)) }
    }

    @Test fun scanFailureMasksCredentialsAndQueryTokensInSnapshotError() = runBlocking {
        val track = TrackInfo(
            id = "trackmask000000000001",
            uri = "spotify:track:mask1",
            title = "Secret Song",
            artist = "Artist",
            artists = listOf("Artist"),
            album = "Album",
            durationMs = 180_000L,
        )
        val initial = runner.startScan(track) {
            throw IllegalStateException(
                "upstream failed at https://alice:s3cr3tPass@cdn.example.com/stream/1.flac?token=tok_secret_123&sig=abc#frag"
            )
        }
        val end = System.currentTimeMillis() + 5_000
        while (runner.scanStatus(initial.scanId)?.status == ScanStatus.RUNNING && System.currentTimeMillis() < end) {
            delay(15)
        }
        val done = runner.scanStatus(initial.scanId)
        assertNotNull(done)
        assertEquals(ScanStatus.DONE, done!!.status)
        assertFalse(done.found)
        assertEquals("error", done.reason)
        val err = done.error
        assertNotNull(err)
        assertTrue("expected redacted URL path to remain, got: $err", err!!.contains("https://cdn.example.com/stream/1.flac"))
        assertFalse("URL userinfo must be masked: $err", err.contains("alice") || err.contains("s3cr3tPass"))
        assertFalse("URL query tokens and fragment must be masked: $err", err.contains("tok_secret_123") || err.contains("sig=abc") || err.contains("#frag"))

        val nullMsgInitial = runner.startScan(track) { throw IllegalStateException() }
        val end2 = System.currentTimeMillis() + 5_000
        while (runner.scanStatus(nullMsgInitial.scanId)?.status == ScanStatus.RUNNING && System.currentTimeMillis() < end2) {
            delay(15)
        }
        val nullMsgDone = runner.scanStatus(nullMsgInitial.scanId)
        assertNotNull(nullMsgDone)
        assertEquals(ScanStatus.DONE, nullMsgDone!!.status)
        assertEquals("error", nullMsgDone.reason)
        assertEquals("IllegalStateException", nullMsgDone.error)
    }

    @Test fun acceptManifestCodecsFiltersDashSeparatelyFromProgressiveAndKeepsLegacyFallback() {
        val aacMpd = Base64.getEncoder().encodeToString(
            """<?xml version="1.0"?><MPD><Period><AdaptationSet mimeType="audio/mp4"><Representation id="1" codecs="mp4a.40.2" bandwidth="256000"/></AdaptationSet></Period></MPD>"""
                .toByteArray(Charsets.UTF_8),
        )
        val flacMpd = Base64.getEncoder().encodeToString(
            """<?xml version="1.0"?><MPD><Period><AdaptationSet mimeType="audio/mp4"><Representation id="1" codecs="flac" bandwidth="1000000"/></AdaptationSet></Period></MPD>"""
                .toByteArray(Charsets.UTF_8),
        )
        val dashAac = AudioStream("", emptyMap(), "application/dash+xml", 8_000L, manifest = aacMpd, codec = "aac")
        val dashAacFromMpd = AudioStream("", emptyMap(), "application/dash+xml", 8_000L, manifest = aacMpd, codec = null)
        val dashFlac = AudioStream("", emptyMap(), "application/dash+xml", 8_000L, manifest = flacMpd, codec = "flac")
        val progressiveAac = AudioStream("https://media.example.com/a.m4a", emptyMap(), "audio/mp4", 8_000L, codec = "aac")

        val flacOnlyDash = Accept(codecs = setOf("flac", "aac"), manifest = true, manifestCodecs = setOf("flac"))
        assertTrue(flacOnlyDash.refusal(dashAac).orEmpty().contains("aac is not one of"))
        assertTrue(flacOnlyDash.refusal(dashAacFromMpd).orEmpty().contains("aac is not one of"))
        assertNull(flacOnlyDash.refusal(dashFlac))
        assertNull(flacOnlyDash.refusal(progressiveAac))

        // Omitted manifestCodecs (null) falls back to codecs for 100% backward compatibility.
        val legacyAccept = Accept(codecs = setOf("flac", "aac"), manifest = true, manifestCodecs = null)
        assertNull(legacyAccept.refusal(dashAac))
        assertNull(legacyAccept.refusal(dashFlac))
        assertNull(legacyAccept.refusal(progressiveAac))

        // Empty manifestCodecs refuses all DASH manifests while still allowing progressive codecs.
        val emptyDashCodecs = Accept(codecs = setOf("flac", "aac"), manifest = true, manifestCodecs = emptySet())
        assertNotNull(emptyDashCodecs.refusal(dashFlac))
        assertNull(emptyDashCodecs.refusal(progressiveAac))
    }

    @Test fun multiSourceScanRefusesDashAacAndFallsBackToProgressiveFlac() = runBlocking {
        val aacMpd = Base64.getEncoder().encodeToString(
            """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"><Period><AdaptationSet mimeType="audio/mp4"><Representation id="1" codecs="mp4a.40.2" bandwidth="256000"><SegmentTemplate timescale="1000" initialization="https://media.example.com/dash/0.mp4" media="https://media.example.com/dash/${'$'}Number${'$'}.mp4" startNumber="1"><SegmentTimeline><S d="4000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""
                .toByteArray(Charsets.UTF_8),
        )
        val dashAacDir = tmp.newFolder("ext-dash-aac")
        File(dashAacDir, "manifest.json").writeText(
            """{"id":"test.runner.dashaac","name":"DASH AAC","version":"1.0.0","versionCode":1,"author":"test","description":"DASH AAC","actions":[{"name":"audio.source","why":"test"}]}""",
        )
        File(dashAacDir, "main.js").writeText(
            """myspoti.provide('audio-source', function () { return { manifest: '$aacMpd', codec: 'aac', durationMs: 8000 }; });""",
        )
        val dashAacZip = ExtensionPackage.pack(dashAacDir)
        val dashAacPkg = ExtensionPackage.read(dashAacZip)
        runner.install(dashAacZip, dashAacPkg, dashAacPkg.manifest.asks().map { it.key }.toSet(), "test")

        val flacZip = ExtensionPackage.pack(File(javaClass.getResource("/ext/flac")!!.toURI()))
        val flacPkg = ExtensionPackage.read(flacZip)
        runner.install(flacZip, flacPkg, flacPkg.manifest.asks().map { it.key }.toSet(), "test")

        runner.setSourceOrder(listOf(dashAacPkg.manifest.id, flacPkg.manifest.id, SPOTIFY_SOURCE))
        val track = TrackInfo(
            id = "trackdashaac00000001",
            uri = "spotify:track:dashaac1",
            title = "DASH Fallback Song",
            artist = "Artist",
            artists = listOf("Artist"),
            album = "Album",
            durationMs = 200_000L,
        )

        // 1) With manifestCodecs=["flac"], 1st source (DASH AAC) is refused and 2nd source (progressive FLAC) wins.
        val scan = runner.startScan(track, Accept(codecs = setOf("flac", "aac"), manifest = true, manifestCodecs = setOf("flac")))
        val deadline = System.currentTimeMillis() + 5_000
        while (runner.scanStatus(scan.scanId)?.status == ScanStatus.RUNNING && System.currentTimeMillis() < deadline) {
            delay(15)
        }
        val done = runner.scanStatus(scan.scanId)
        assertNotNull(done)
        assertEquals(ScanStatus.DONE, done!!.status)
        assertTrue(done.found)
        assertEquals(flacPkg.manifest.id, done.audioResult?.stream?.providerId)
        assertNull(done.audioResult?.stream?.manifest)
        val dashItem = done.items.first { it.id == dashAacPkg.manifest.id }
        assertEquals("skipped", dashItem.state)
        assertTrue(dashItem.detail.orEmpty().contains("aac is not one of"))
        assertTrue(done.items.first { it.id == flacPkg.manifest.id }.chosen)

        // 2) With manifestCodecs omitted (null), DASH AAC is accepted via codecs fallback.
        val legacyScan = runner.startScan(track, Accept(codecs = setOf("flac", "aac"), manifest = true, manifestCodecs = null))
        val deadline2 = System.currentTimeMillis() + 5_000
        while (runner.scanStatus(legacyScan.scanId)?.status == ScanStatus.RUNNING && System.currentTimeMillis() < deadline2) {
            delay(15)
        }
        val legacyDone = runner.scanStatus(legacyScan.scanId)
        assertNotNull(legacyDone)
        assertEquals(ScanStatus.DONE, legacyDone!!.status)
        assertTrue(legacyDone.found)
        assertEquals(dashAacPkg.manifest.id, legacyDone.audioResult?.stream?.providerId)
        assertNotNull(legacyDone.audioResult?.stream?.manifest)
    }
}
