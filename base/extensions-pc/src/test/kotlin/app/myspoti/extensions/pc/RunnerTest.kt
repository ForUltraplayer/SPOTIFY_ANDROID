// @file RunnerTest.kt
// @brief Unit tests for Runner's firstInOrderWithin grace policy, scan job eviction, and direct scanAudio behavior.
package app.myspoti.extensions.pc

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
}
