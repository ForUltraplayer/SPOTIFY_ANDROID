/**
 * @file ExtensionScanTest.kt
 * @brief 확장 수동 일괄 스캔 모델, 24종 사유 분류·우선순위, PlayAttempt 변환, URL 마스킹 및 동시성 게이트 단위 테스트.
 */
package com.music.spotui.extensions

import app.myspoti.extensions.Outcome
import app.myspoti.extensions.PlayAttempt
import com.music.spotui.data.offline.ExtStreamCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ExtensionScanTest {

    private fun item(
        id: String,
        reason: UnconnectedReason?,
        status: ScanStatus = if (reason == null) ScanStatus.CONNECTED else ScanStatus.UNCONNECTED,
        detail: String? = null,
        httpStatus: Int? = null,
    ) = ExtensionScanItem(
        extensionId = id,
        name = id,
        orderIndex = 0,
        status = status,
        reason = reason,
        detail = detail,
        httpStatus = httpStatus,
    )

    @Test
    fun all24UnconnectedReasonsAreDefinedAndReachable() {
        assertEquals(24, UnconnectedReason.entries.size)

        // Every individual reason (except DISABLED and NOT_NEEDED which map to NO_AUDIO_SOURCE_ON when alone)
        // must produce a deterministic non-null summary when presented alone.
        val expectedSingle = mapOf(
            UnconnectedReason.DATA_SAVER to UnconnectedReason.DATA_SAVER,
            UnconnectedReason.OFFLINE to UnconnectedReason.OFFLINE,
            UnconnectedReason.REMOTE_DEVICE to UnconnectedReason.REMOTE_DEVICE,
            UnconnectedReason.CAST_ACTIVE to UnconnectedReason.CAST_ACTIVE,
            UnconnectedReason.JAM_MEMBER to UnconnectedReason.JAM_MEMBER,
            UnconnectedReason.NO_AUDIO_SOURCE_ON to UnconnectedReason.NO_AUDIO_SOURCE_ON,
            UnconnectedReason.NO_ISRC_NOT_READY to UnconnectedReason.NO_ISRC_NOT_READY,
            UnconnectedReason.STARTING to UnconnectedReason.STARTING,
            UnconnectedReason.DISABLED to UnconnectedReason.NO_AUDIO_SOURCE_ON,
            UnconnectedReason.BELOW_SPOTIFY to UnconnectedReason.BELOW_SPOTIFY,
            UnconnectedReason.INACTIVE to UnconnectedReason.INACTIVE,
            UnconnectedReason.COOLDOWN to UnconnectedReason.COOLDOWN,
            UnconnectedReason.RECENT_MISS to UnconnectedReason.RECENT_MISS,
            UnconnectedReason.NOT_NEEDED to UnconnectedReason.NO_AUDIO_SOURCE_ON,
            UnconnectedReason.NOT_FOUND to UnconnectedReason.NOT_FOUND,
            UnconnectedReason.SIGN_IN_REQUIRED to UnconnectedReason.SIGN_IN_REQUIRED,
            UnconnectedReason.RATE_LIMITED to UnconnectedReason.RATE_LIMITED,
            UnconnectedReason.QUALITY_UNAVAILABLE to UnconnectedReason.QUALITY_UNAVAILABLE,
            UnconnectedReason.SERVER_DOWN to UnconnectedReason.SERVER_DOWN,
            UnconnectedReason.NETWORK_OR_TIMEOUT to UnconnectedReason.NETWORK_OR_TIMEOUT,
            UnconnectedReason.BUSY to UnconnectedReason.BUSY,
            UnconnectedReason.EXTENSION_ERROR to UnconnectedReason.EXTENSION_ERROR,
            UnconnectedReason.STREAM_REFUSED to UnconnectedReason.STREAM_REFUSED,
            UnconnectedReason.STREAM_OPEN_FAILED to UnconnectedReason.STREAM_OPEN_FAILED,
        )
        assertEquals(UnconnectedReason.entries.toSet(), expectedSingle.keys)
        for ((reason, expected) in expectedSingle) {
            val status = if (reason in setOf(
                    UnconnectedReason.DISABLED,
                    UnconnectedReason.BELOW_SPOTIFY,
                    UnconnectedReason.INACTIVE,
                    UnconnectedReason.COOLDOWN,
                    UnconnectedReason.RECENT_MISS,
                    UnconnectedReason.NOT_NEEDED,
                )
            ) ScanStatus.SKIPPED else ScanStatus.UNCONNECTED
            assertEquals("Failed for $reason", expected, UnconnectedSummary.pick(listOf(item("ext", reason, status))))
        }
    }

    @Test
    fun summaryPriorityFollowsSpecificationOrder() {
        // Connected item returns null when no global block is active.
        assertNull(
            UnconnectedSummary.pick(
                listOf(
                    item("a", null, ScanStatus.CONNECTED),
                    item("b", UnconnectedReason.NOT_NEEDED, ScanStatus.SKIPPED),
                ),
            ),
        )

        // Priority 1: Global blocks outrank stream open failures and sign-in.
        assertEquals(
            UnconnectedReason.DATA_SAVER,
            UnconnectedSummary.pick(
                listOf(item("a", UnconnectedReason.STREAM_REFUSED)),
                globalReason = UnconnectedReason.DATA_SAVER,
            ),
        )
        assertEquals(
            UnconnectedReason.OFFLINE,
            UnconnectedSummary.pick(
                listOf(item("a", UnconnectedReason.SIGN_IN_REQUIRED)),
                globalReason = UnconnectedReason.OFFLINE,
            ),
        )

        // Priority 2: STREAM_REFUSED > STREAM_OPEN_FAILED > SIGN_IN_REQUIRED
        assertEquals(
            UnconnectedReason.STREAM_REFUSED,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NOT_FOUND),
                    item("b", UnconnectedReason.STREAM_REFUSED),
                    item("c", UnconnectedReason.STREAM_OPEN_FAILED),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.STREAM_OPEN_FAILED,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.SIGN_IN_REQUIRED),
                    item("b", UnconnectedReason.STREAM_OPEN_FAILED),
                ),
            ),
        )

        // Priority 3: SIGN_IN_REQUIRED > INACTIVE > RATE_LIMITED
        assertEquals(
            UnconnectedReason.SIGN_IN_REQUIRED,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NOT_FOUND),
                    item("b", UnconnectedReason.SIGN_IN_REQUIRED),
                    item("c", UnconnectedReason.INACTIVE, ScanStatus.SKIPPED),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.INACTIVE,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.RATE_LIMITED),
                    item("b", UnconnectedReason.INACTIVE, ScanStatus.SKIPPED),
                ),
            ),
        )

        // Priority 4: RATE_LIMITED > QUALITY_UNAVAILABLE > COOLDOWN > BUSY
        assertEquals(
            UnconnectedReason.RATE_LIMITED,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.QUALITY_UNAVAILABLE),
                    item("b", UnconnectedReason.RATE_LIMITED),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.QUALITY_UNAVAILABLE,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.COOLDOWN, ScanStatus.SKIPPED),
                    item("b", UnconnectedReason.QUALITY_UNAVAILABLE),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.COOLDOWN,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.BUSY),
                    item("b", UnconnectedReason.COOLDOWN, ScanStatus.SKIPPED),
                ),
            ),
        )

        // Priority 5: BUSY > STARTING > all-active SERVER_DOWN/NETWORK_OR_TIMEOUT > EXTENSION_ERROR
        assertEquals(
            UnconnectedReason.BUSY,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.STARTING, ScanStatus.SKIPPED),
                    item("b", UnconnectedReason.BUSY),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.STARTING,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("b", UnconnectedReason.STARTING, ScanStatus.SKIPPED),
                ),
            ),
        )

        // All active NETWORK_OR_TIMEOUT vs partial NOT_FOUND.
        assertEquals(
            UnconnectedReason.NETWORK_OR_TIMEOUT,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("b", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("c", UnconnectedReason.DISABLED, ScanStatus.SKIPPED),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.SERVER_DOWN,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("b", UnconnectedReason.SERVER_DOWN),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.NOT_FOUND,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("b", UnconnectedReason.NOT_FOUND),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.EXTENSION_ERROR,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.NETWORK_OR_TIMEOUT),
                    item("b", UnconnectedReason.EXTENSION_ERROR),
                    item("c", UnconnectedReason.NOT_FOUND),
                ),
            ),
        )

        // Priority 6: NO_AUDIO_SOURCE_ON vs all BELOW_SPOTIFY.
        assertEquals(UnconnectedReason.NO_AUDIO_SOURCE_ON, UnconnectedSummary.pick(emptyList()))
        assertEquals(
            UnconnectedReason.NO_AUDIO_SOURCE_ON,
            UnconnectedSummary.pick(listOf(item("a", UnconnectedReason.DISABLED, ScanStatus.SKIPPED))),
        )
        assertEquals(
            UnconnectedReason.BELOW_SPOTIFY,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.BELOW_SPOTIFY, ScanStatus.SKIPPED),
                    item("b", UnconnectedReason.DISABLED, ScanStatus.SKIPPED),
                ),
            ),
        )

        // Priority 7: RECENT_MISS > NOT_FOUND.
        assertEquals(
            UnconnectedReason.RECENT_MISS,
            UnconnectedSummary.pick(
                listOf(
                    item("a", UnconnectedReason.RECENT_MISS, ScanStatus.SKIPPED),
                    item("b", UnconnectedReason.NOT_FOUND),
                ),
            ),
        )
    }

    @Test
    fun playAttemptConversionCoversAllOutcomesSkippedReasonsOpenErrorsAndMasksUrls() {
        val secretUrl = "https://user:pass@cdn.example.com/stream/42?token=supersecret&sig=xyz#frag"
        val attempt = PlayAttempt(
            id = 7L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(
                PlayAttempt.Ask("ext_inactive", "skipped", 0, skippedReason = "inactive: auth expired at $secretUrl"),
                PlayAttempt.Ask("ext_cooldown", "skipped", 0, skippedReason = "set aside: rate-limited, 42 s left"),
                PlayAttempt.Ask("ext_disabled", "skipped", 0, skippedReason = "disabled: crashed 3 times"),
                PlayAttempt.Ask("ext_below", "skipped", 0, skippedReason = "below Spotify"),
                PlayAttempt.Ask("ext_busy", "skipped", 12, skippedReason = "busy: earlier call"),
                PlayAttempt.Ask("ext_not_needed", "skipped", 120, skippedReason = "not needed: another source answered first"),
                PlayAttempt.Ask("ext_not_found", "not-found", 95),
                PlayAttempt.Ask("ext_sign_in", "sign-in", 40, detail = "open $secretUrl"),
                PlayAttempt.Ask("ext_rate", "rate-limited", 50),
                PlayAttempt.Ask("ext_quality", "quality-unavailable", 60, detail = "FLAC, AAC"),
                PlayAttempt.Ask("ext_down", "server-down", 70),
                PlayAttempt.Ask("ext_net", "network", 80, detail = "http: timeout $secretUrl"),
                PlayAttempt.Ask("ext_bug", "bug", 90, detail = "TypeError at $secretUrl"),
                PlayAttempt.Ask("ext_avail", "found", 110),
            ),
            chosen = null,
            fallback = "Spotify: no extension had it",
        )

        val items = ExtensionScan.fromPlayAttempt(attempt, nameOf = { "Name-$it" })
        assertEquals(14, items.size)

        val byId = items.associateBy { it.extensionId }
        assertEquals(UnconnectedReason.INACTIVE, byId.getValue("ext_inactive").reason)
        assertFalse(byId.getValue("ext_inactive").detail.orEmpty().contains("supersecret"))
        assertFalse(byId.getValue("ext_inactive").detail.orEmpty().contains("user:pass"))
        assertTrue(byId.getValue("ext_inactive").detail.orEmpty().contains("https://cdn.example.com/stream/42"))

        assertEquals(UnconnectedReason.COOLDOWN, byId.getValue("ext_cooldown").reason)
        assertEquals("rate-limited, 42 s left", byId.getValue("ext_cooldown").detail)
        assertEquals(UnconnectedReason.DISABLED, byId.getValue("ext_disabled").reason)
        assertEquals("crashed 3 times", byId.getValue("ext_disabled").detail)
        assertEquals(UnconnectedReason.BELOW_SPOTIFY, byId.getValue("ext_below").reason)
        assertEquals(UnconnectedReason.BUSY, byId.getValue("ext_busy").reason)
        assertEquals(ScanStatus.UNCONNECTED, byId.getValue("ext_busy").status)
        assertEquals(UnconnectedReason.NOT_NEEDED, byId.getValue("ext_not_needed").reason)
        assertEquals(UnconnectedReason.NOT_FOUND, byId.getValue("ext_not_found").reason)
        assertEquals(UnconnectedReason.SIGN_IN_REQUIRED, byId.getValue("ext_sign_in").reason)
        assertFalse(byId.getValue("ext_sign_in").detail.orEmpty().contains("supersecret"))
        assertEquals(UnconnectedReason.RATE_LIMITED, byId.getValue("ext_rate").reason)
        assertEquals(UnconnectedReason.QUALITY_UNAVAILABLE, byId.getValue("ext_quality").reason)
        assertEquals("FLAC, AAC", byId.getValue("ext_quality").detail)
        assertEquals(UnconnectedReason.SERVER_DOWN, byId.getValue("ext_down").reason)
        assertEquals(UnconnectedReason.NETWORK_OR_TIMEOUT, byId.getValue("ext_net").reason)
        assertFalse(byId.getValue("ext_net").detail.orEmpty().contains("supersecret"))
        assertEquals(UnconnectedReason.EXTENSION_ERROR, byId.getValue("ext_bug").reason)
        assertFalse(byId.getValue("ext_bug").detail.orEmpty().contains("supersecret"))
        assertEquals(ScanStatus.AVAILABLE, byId.getValue("ext_avail").status)
        assertNull(byId.getValue("ext_avail").reason)
    }

    @Test
    fun playAttemptOpenFailureMapsToStreamRefusedAndStreamOpenFailed() {
        val refusedAttempt = PlayAttempt(
            id = 1L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(PlayAttempt.Ask("ext1", "found", 120)),
            chosen = "ext1",
            announced = "FLAC · 16-bit · 44.1 kHz",
            open = PlayAttempt.Open(ok = false, ms = 85, httpStatus = 403, error = "HTTP 403 https://host/a?token=abc"),
        )
        val refusedItems = ExtensionScan.fromPlayAttempt(refusedAttempt)
        assertEquals(ScanStatus.UNCONNECTED, refusedItems.single().status)
        assertEquals(UnconnectedReason.STREAM_REFUSED, refusedItems.single().reason)
        assertEquals(403, refusedItems.single().httpStatus)
        assertFalse(refusedItems.single().detail.orEmpty().contains("token=abc"))
        assertEquals(UnconnectedReason.STREAM_REFUSED, ExtensionScan.summaryOf(refusedAttempt))

        val failedAttempt = refusedAttempt.copy(
            open = PlayAttempt.Open(ok = false, ms = 110, httpStatus = 502, error = "Bad Gateway"),
        )
        val failedItems = ExtensionScan.fromPlayAttempt(failedAttempt)
        assertEquals(UnconnectedReason.STREAM_OPEN_FAILED, failedItems.single().reason)
        assertEquals(502, failedItems.single().httpStatus)
        assertEquals(UnconnectedReason.STREAM_OPEN_FAILED, ExtensionScan.summaryOf(failedAttempt))

        val okAttempt = refusedAttempt.copy(
            open = PlayAttempt.Open(ok = true, ms = 40, httpStatus = 200),
        )
        val okItems = ExtensionScan.fromPlayAttempt(okAttempt)
        assertEquals(ScanStatus.CONNECTED, okItems.single().status)
        assertNull(okItems.single().reason)
        assertNull(ExtensionScan.summaryOf(okAttempt))
    }

    @Test
    fun itemFromOutcomeHandlesAll9OutcomesAndQualityAvailable() {
        val qItem = ExtensionScan.itemFromOutcome(
            "ext1",
            "Ext 1",
            0,
            Outcome.QualityUnavailable(available = listOf("AAC 256", "MP3 320"), detail = "no lossless"),
            elapsedMs = 45,
        )
        assertEquals(UnconnectedReason.QUALITY_UNAVAILABLE, qItem.reason)
        assertEquals("no lossless · AAC 256, MP3 320", qItem.detail)

        val busyItem = ExtensionScan.itemFromOutcome("ext2", "Ext 2", 1, Outcome.Skipped("busy: queued"), elapsedMs = 5)
        assertEquals(UnconnectedReason.BUSY, busyItem.reason)
        assertEquals(ScanStatus.UNCONNECTED, busyItem.status)

        val foundItem = ExtensionScan.itemFromOutcome("ext3", "Ext 3", 2, Outcome.Found, elapsedMs = 20, announcedQuality = "FLAC", connected = true)
        assertEquals(ScanStatus.CONNECTED, foundItem.status)
        assertNull(foundItem.reason)
        assertEquals("FLAC", foundItem.announcedQuality)
    }

    @Test
    fun globalFallbackNotesMapToExpectedReasons() {
        val noIsrc = PlayAttempt(id = 1, at = 0, trackId = "t1", title = "T", fallback = "Spotify: no ISRC yet (Spotify not ready)")
        assertEquals(UnconnectedReason.NO_ISRC_NOT_READY, ExtensionScan.summaryOf(noIsrc))

        val recentMiss = PlayAttempt(id = 2, at = 0, trackId = "t1", title = "T", fallback = "Spotify: no extension had it under a minute ago, not asked again")
        assertEquals(UnconnectedReason.RECENT_MISS, ExtensionScan.summaryOf(recentMiss))

        val noSource = PlayAttempt(id = 3, at = 0, trackId = "t1", title = "T", fallback = "Spotify: no source to ask")
        assertEquals(UnconnectedReason.NO_AUDIO_SOURCE_ON, ExtensionScan.summaryOf(noSource))

        // P2-1: automatic scan with empty asked + "no source to ask" and extraItems=[BELOW_SPOTIFY] classifies as BELOW_SPOTIFY.
        assertEquals(
            UnconnectedReason.BELOW_SPOTIFY,
            ExtensionScan.summaryOf(
                noSource,
                extraItems = listOf(item("ext_below", UnconnectedReason.BELOW_SPOTIFY, ScanStatus.SKIPPED)),
            ),
        )
        assertEquals(
            UnconnectedReason.BELOW_SPOTIFY,
            ExtensionScan.summaryOf(
                noSource,
                extraItems = listOf(
                    item("ext_disabled", UnconnectedReason.DISABLED, ScanStatus.SKIPPED),
                    item("ext_below", UnconnectedReason.BELOW_SPOTIFY, ScanStatus.SKIPPED),
                ),
            ),
        )
        assertEquals(
            UnconnectedReason.NO_AUDIO_SOURCE_ON,
            ExtensionScan.summaryOf(
                noSource,
                extraItems = listOf(item("ext_disabled", UnconnectedReason.DISABLED, ScanStatus.SKIPPED)),
            ),
        )

        // P1-3: cancelled pre-wait manual scan with empty asked must not be misclassified as NO_AUDIO_SOURCE_ON.
        val cancelled = PlayAttempt(id = 4, at = 0, trackId = "t1", title = "T", asked = emptyList(), fallback = "manual scan cancelled")
        assertNull(ExtensionScan.summaryOf(cancelled))
    }

    @Test
    fun effectiveDoneScanDropsStaleFailedAndExpiredGlobalBlockResults() {
        val switched = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 10L,
            switchedToId = "ext1",
            summaryReason = null,
            items = listOf(item("ext1", null, ScanStatus.CONNECTED)),
        )
        val okAttempt = PlayAttempt(
            id = 10L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            chosen = "ext1",
            open = PlayAttempt.Open(ok = true, ms = 30, httpStatus = 200),
        )
        assertEquals(switched, ExtensionScan.effectiveDoneScan(switched, okAttempt, blockReason = null))
        assertEquals(switched, ExtensionScan.effectiveDoneScan(switched, attempt = null, blockReason = null))

        // Stream open failure on the same attempt supersedes Done(switchedToId).
        val openFailed = okAttempt.copy(open = PlayAttempt.Open(ok = false, ms = 80, httpStatus = 403, error = "Forbidden"))
        assertNull(ExtensionScan.effectiveDoneScan(switched, openFailed, blockReason = null))

        // Playback error on the same attempt supersedes Done(switchedToId).
        val playbackError = okAttempt.copy(error = "ExoPlaybackException")
        assertNull(ExtensionScan.effectiveDoneScan(switched, playbackError, blockReason = null))

        // Newer attempt id (e.g. switchSource / retry) supersedes earlier Done.
        val newerAttempt = okAttempt.copy(id = 11L, chosen = null, open = null)
        assertNull(ExtensionScan.effectiveDoneScan(switched, newerAttempt, blockReason = null))

        // Pre-scan global block Done expires as soon as blockReason clears.
        val blockedDone = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = null,
            switchedToId = null,
            summaryReason = UnconnectedReason.DATA_SAVER,
            items = emptyList(),
        )
        assertEquals(blockedDone, ExtensionScan.effectiveDoneScan(blockedDone, attempt = null, blockReason = UnconnectedReason.DATA_SAVER))
        assertNull(ExtensionScan.effectiveDoneScan(blockedDone, attempt = null, blockReason = null))
    }

    @Test
    fun manualScanGateEnforcesSingleFlightCancellationAndStaleTrackDetection() {
        val gate = ManualScanGate()

        // Single-flight: second begin fails while first is active.
        val first = gate.tryBegin("trackA", routeAsk = 10)
        assertNotNull(first)
        assertNull(gate.tryBegin("trackA", routeAsk = 10))
        assertNull(gate.tryBegin("trackB", routeAsk = 11))

        // Matching snapshot -> APPLY.
        assertEquals(
            ScanApplyDecision.APPLY,
            gate.decideApply(first!!, currentTrackId = "trackA", currentRouteAsk = 10, isRouting = false),
        )

        // Track changed -> STALE_TRACK.
        assertEquals(
            ScanApplyDecision.STALE_TRACK,
            gate.decideApply(first, currentTrackId = "trackB", currentRouteAsk = 10, isRouting = false),
        )

        // routeAsk incremented -> STALE_TRACK.
        assertEquals(
            ScanApplyDecision.STALE_TRACK,
            gate.decideApply(first, currentTrackId = "trackA", currentRouteAsk = 11, isRouting = false),
        )

        // Global block appeared mid-scan -> STALE_TRACK.
        assertEquals(
            ScanApplyDecision.STALE_TRACK,
            gate.decideApply(first, currentTrackId = "trackA", currentRouteAsk = 10, isRouting = false, blockReason = UnconnectedReason.REMOTE_DEVICE),
        )

        // Cancel invalidates first ticket and allows starting a new scan with strictly larger seq.
        assertEquals(first, gate.cancel())
        assertFalse(gate.isActive(first))
        assertEquals(
            ScanApplyDecision.CANCELLED,
            gate.decideApply(first, currentTrackId = "trackA", currentRouteAsk = 10, isRouting = false),
        )

        val second = gate.tryBegin("trackA", routeAsk = 11)
        assertNotNull(second)
        assertTrue(second!!.seq > first.seq)
        gate.finish(second)
        assertNull(gate.current())
    }

    @Test
    fun manualScanHoldIsIdempotentAndSuppressesWarmPriority() {
        val count = AtomicInteger(0)
        count.incrementAndGet()
        val hold = ManualScanHold { count.decrementAndGet() }
        assertEquals(1, count.get())
        hold.release()
        hold.release() // Second release must be a no-op.
        assertEquals(0, count.get())

        val extHold = ExtensionAudio.beginManualScan()
        assertTrue(ExtensionAudio.isManualPriority())
        extHold.release()
        extHold.release()
        assertFalse(ExtensionAudio.isManualPriority())
    }

    @Test
    fun hybridDispatchCancelsLowerPriorityOnSuccessAndCollectsAllOnFailure() = runBlocking {
        // 1. Hybrid success: priority 1 answers fast -> slow priority 2 is cancelled.
        val slowCancelled = AtomicBoolean(false)
        val slowGate = CompletableDeferred<Unit>()
        val winner = HookDispatch.firstInOrderWithin(listOf("fast", "slow"), graceMs = 200L) { id ->
            if (id == "fast") {
                "stream-fast"
            } else {
                try {
                    slowGate.await()
                    "stream-slow"
                } catch (e: CancellationException) {
                    slowCancelled.set(true)
                    throw e
                }
            }
        }
        assertEquals("fast" to "stream-fast", winner)
        assertTrue("Lower-priority extension should be cancelled once higher-priority answers", slowCancelled.get())

        // 2. All fail: waits for every source to report its failure.
        val finished = AtomicInteger(0)
        val none = HookDispatch.firstInOrderWithin(listOf("a", "b", "c"), graceMs = 100L) { id ->
            delay(if (id == "c") 40L else 10L)
            finished.incrementAndGet()
            null
        }
        assertNull(none)
        assertEquals(3, finished.get())

        // 3. Lower priority answers early, higher priority answers within graceMs -> higher priority wins.
        val higherInGrace = HookDispatch.firstInOrderWithin(listOf("high", "low"), graceMs = 300L) { id ->
            if (id == "high") {
                delay(60L)
                "stream-high"
            } else {
                "stream-low"
            }
        }
        assertEquals("high" to "stream-high", higherInGrace)

        // 4. Lower priority answers early, higher priority exceeds graceMs -> lower priority wins and higher is cancelled.
        val highCancelled = AtomicBoolean(false)
        val highGate = CompletableDeferred<Unit>()
        val lowerAfterGrace = HookDispatch.firstInOrderWithin(listOf("high", "low"), graceMs = 80L) { id ->
            if (id == "high") {
                try {
                    highGate.await()
                    "stream-high"
                } catch (e: CancellationException) {
                    highCancelled.set(true)
                    throw e
                }
            } else {
                delay(10L)
                "stream-low"
            }
        }
        assertEquals("low" to "stream-low", lowerAfterGrace)
        assertTrue("Higher-priority source exceeding graceMs should be cancelled", highCancelled.get())
    }

    @Test
    fun synchronizedGatePreventsToctouProgressOverwriteAndPreservesNewScanOwnership() {
        val gate = ManualScanGate()
        val lock = Any()
        var state: ExtensionScanState = ExtensionScanState.Idle
        var busy: String? = null

        val first = synchronized(lock) {
            gate.tryBegin("track1", routeAsk = 1)!!.also {
                busy = "scan-1"
                state = ExtensionScanState.Scanning("track1", 0, 2, emptyList())
            }
        }

        // Cancel first scan atomically under lock.
        synchronized(lock) {
            assertEquals(first, gate.cancel())
            busy = null
            state = ExtensionScanState.Done("track1", attemptId = null, switchedToId = null, summaryReason = null, items = emptyList(), cancelled = true)
        }

        // Late IO progress from cancelled first scan must NOT overwrite Done with Scanning.
        synchronized(lock) {
            if (gate.isActive(first)) {
                state = ExtensionScanState.Scanning("track1", 1, 2, emptyList())
            }
        }
        val afterCancel = state as? ExtensionScanState.Done
        assertNotNull(afterCancel)
        assertTrue(afterCancel!!.cancelled)

        // Second scan begins immediately after cancellation.
        val second = synchronized(lock) {
            gate.tryBegin("track1", routeAsk = 1)!!.also {
                busy = "scan-2"
                state = ExtensionScanState.Scanning("track1", 0, 2, emptyList())
            }
        }

        // First scan finishes and evaluates decideApply -> CANCELLED, must NOT clear second scan's busy/ticket.
        val decision = synchronized(lock) {
            gate.decideApply(first, currentTrackId = "track1", currentRouteAsk = 1, isRouting = false)
        }
        assertEquals(ScanApplyDecision.CANCELLED, decision)
        assertEquals(second, gate.current())
        assertEquals("scan-2", busy)
        assertTrue(state is ExtensionScanState.Scanning)
    }

    @Test
    fun backgroundToastGateShowsOnlyWhenUiHiddenAndNotCancelledOrStale() {
        val switched = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 1L,
            switchedToId = "qobuz",
            summaryReason = null,
            items = emptyList(),
        )
        val unconnected = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 2L,
            switchedToId = null,
            summaryReason = UnconnectedReason.NOT_FOUND,
            items = emptyList(),
        )
        val cancelled = unconnected.copy(summaryReason = null, cancelled = true)
        val stale = unconnected.copy(staleTrack = true)

        assertTrue(ExtensionScan.shouldShowBackgroundToast(switched, uiVisible = false))
        assertTrue(ExtensionScan.shouldShowBackgroundToast(unconnected, uiVisible = false))
        assertFalse(ExtensionScan.shouldShowBackgroundToast(switched, uiVisible = true))
        assertFalse(ExtensionScan.shouldShowBackgroundToast(unconnected, uiVisible = true))
        assertFalse(ExtensionScan.shouldShowBackgroundToast(cancelled, uiVisible = false))
        assertFalse(ExtensionScan.shouldShowBackgroundToast(stale, uiVisible = false))
    }

    @Test
    fun parseEngineDetailRecognizesKnownEngineStringsAndIgnoresThirdPartyText() {
        assertEquals(
            EngineDetail.CooldownLeft("rate-limited", 42),
            ExtensionScan.parseEngineDetail("rate-limited, 42 s left"),
        )
        assertEquals(
            EngineDetail.CooldownLeft("server-down", 300),
            ExtensionScan.parseEngineDetail("server-down, 300 s left"),
        )
        assertEquals(
            EngineDetail.CooldownLeft("network", 30),
            ExtensionScan.parseEngineDetail("network, 30 s left"),
        )
        assertEquals(
            EngineDetail.CooldownLeft("network error", 30),
            ExtensionScan.parseEngineDetail("network error, 30 s left"),
        )
        assertEquals(EngineDetail.NotRunning, ExtensionScan.parseEngineDetail("not running"))
        assertEquals(EngineDetail.NotRunning, ExtensionScan.parseEngineDetail("ext.foo is not running"))
        assertEquals(EngineDetail.BusyEarlier, ExtensionScan.parseEngineDetail("busy with earlier calls: not run"))
        assertEquals(EngineDetail.ReportedFailure, ExtensionScan.parseEngineDetail("the extension said it failed"))
        assertEquals(EngineDetail.ConflictKept, ExtensionScan.parseEngineDetail("kept the extension it conflicts with"))
        assertEquals(EngineDetail.ReplacedBy("tidal"), ExtensionScan.parseEngineDetail("replaced by tidal"))
        assertEquals(EngineDetail.FailedRepeatedly, ExtensionScan.parseEngineDetail("failed 3 times in a row: crash"))
        assertEquals(EngineDetail.FaultTurnedOff, ExtensionScan.parseEngineDetail("turned off: syntax error"))
        assertEquals(EngineDetail.NoDetail, ExtensionScan.parseEngineDetail("no detail"))

        // Unknown third-party text returns null so UI keeps it masked inside diagnostics.
        assertNull(ExtensionScan.parseEngineDetail("auth expired"))
        assertNull(ExtensionScan.parseEngineDetail("TypeError at line 12"))
        assertNull(ExtensionScan.parseEngineDetail("   "))
        assertNull(ExtensionScan.parseEngineDetail(null))
    }

    @Test
    fun switchingStatePreservesAttemptAndItemsUntilOpenSettles() {
        val switching = ExtensionScanState.Switching(
            trackId = "t1",
            attemptId = 99L,
            extensionId = "qobuz",
            extensionName = "Qobuz",
            items = listOf(item("qobuz", null, ScanStatus.AVAILABLE)),
        )
        assertEquals("t1", switching.trackId)
        assertEquals(99L, switching.attemptId)
        assertEquals("qobuz", switching.extensionId)
        assertEquals("Qobuz", switching.extensionName)
        assertEquals(ScanStatus.AVAILABLE, switching.items.single().status)
    }

    @Test
    fun settleSwitchingHandlesHttpRefusalRetrySucceededOnSameOrSecondExtension() {
        val scanItems = listOf(
            item("ext1", null, ScanStatus.CONNECTED),
            item("ext2", UnconnectedReason.NOT_NEEDED, ScanStatus.SKIPPED),
        )
        val switchingItems = listOf(
            item("ext1", null, ScanStatus.AVAILABLE),
            item("ext2", UnconnectedReason.NOT_NEEDED, ScanStatus.SKIPPED),
        )
        val initialAttempt = PlayAttempt(
            id = 10L,
            at = 1_000L,
            trackId = "t1",
            title = "Track",
            asked = listOf(PlayAttempt.Ask("ext1", "found", 90)),
            chosen = "ext1",
            fallback = "asked the extensions again: its address was refused (expired or gone)",
        )

        // 1. Retry succeeded on the same extension (new attempt #11).
        val retrySame = PlayAttempt(
            id = 11L,
            at = 1_500L,
            trackId = "t1",
            title = "Track",
            asked = listOf(PlayAttempt.Ask("ext1", "found", 70)),
            chosen = "ext1",
            open = PlayAttempt.Open(ok = true, ms = 120, httpStatus = 200),
        )
        val settledSame = ExtensionScan.settleSwitching(
            trackId = "t1",
            scanAttemptId = 10L,
            requestedExtensionId = "ext1",
            scanItems = scanItems,
            switchingItems = switchingItems,
            attemptsNewestFirst = listOf(retrySame, initialAttempt),
            localActive = true,
            localTrackId = "t1",
            currentProviderId = "ext1",
            nameOf = { if (it == "ext1") "Ext One" else "Ext Two" },
        )
        assertEquals("ext1", settledSame.switchedToId)
        assertEquals(11L, settledSame.attemptId)
        assertNull(settledSame.summaryReason)
        assertEquals(ScanStatus.CONNECTED, settledSame.items.single { it.extensionId == "ext1" }.status)

        // 2. Retry after HTTP 401/403/404/410 succeeded on 2nd-priority extension ext2 (#12).
        val retrySecond = PlayAttempt(
            id = 12L,
            at = 1_800L,
            trackId = "t1",
            title = "Track",
            asked = listOf(
                PlayAttempt.Ask("ext1", "not-found", 60),
                PlayAttempt.Ask("ext2", "found", 85),
            ),
            chosen = "ext2",
            open = PlayAttempt.Open(ok = true, ms = 140, httpStatus = 200),
        )
        val settledSecond = ExtensionScan.settleSwitching(
            trackId = "t1",
            scanAttemptId = 10L,
            requestedExtensionId = "ext1",
            scanItems = scanItems,
            switchingItems = switchingItems,
            attemptsNewestFirst = listOf(retrySecond, initialAttempt),
            localActive = true,
            localTrackId = "t1",
            currentProviderId = "ext2",
            nameOf = { if (it == "ext1") "Ext One" else "Ext Two" },
        )
        assertEquals("ext2", settledSecond.switchedToId)
        assertEquals(12L, settledSecond.attemptId)
        assertNull(settledSecond.summaryReason)
        assertEquals(ScanStatus.CONNECTED, settledSecond.items.single { it.extensionId == "ext2" }.status)
        assertEquals(ScanStatus.UNCONNECTED, settledSecond.items.single { it.extensionId == "ext1" }.status)
    }

    @Test
    fun settleSwitchingPreservesStreamRefusedWhenRetryFailsAndFallsBackToSpotify() {
        val scanItems = listOf(item("ext1", null, ScanStatus.CONNECTED))
        val switchingItems = listOf(item("ext1", null, ScanStatus.AVAILABLE))

        for (code in listOf(401, 403, 404, 410)) {
            // Original attempt #10 gets open(ok=false, httpStatus=code) because retry #11 has chosen=null.
            val originalFailed = PlayAttempt(
                id = 10L,
                at = 1_000L,
                trackId = "t1",
                title = "Track",
                asked = listOf(PlayAttempt.Ask("ext1", "found", 90)),
                chosen = "ext1",
                open = PlayAttempt.Open(ok = false, ms = 150, httpStatus = code, error = "refused HTTP $code"),
                fallback = "asked the extensions again: its address was refused (expired or gone)",
            )
            val emptyRetry = PlayAttempt(
                id = 11L,
                at = 1_300L,
                trackId = "t1",
                title = "Track",
                asked = listOf(PlayAttempt.Ask("ext1", "not-found", 80)),
                chosen = null,
                fallback = "Spotify: no extension had it",
            )

            assertEquals(
                originalFailed,
                ExtensionScan.findSettledAttempt(listOf(emptyRetry, originalFailed), "t1", 10L),
            )

            val done = ExtensionScan.settleSwitching(
                trackId = "t1",
                scanAttemptId = 10L,
                requestedExtensionId = "ext1",
                scanItems = scanItems,
                switchingItems = switchingItems,
                attemptsNewestFirst = listOf(emptyRetry, originalFailed),
                localActive = false,
                localTrackId = null,
                currentProviderId = null,
                fallbackToSpotify = true,
            )
            assertNull("HTTP $code must settle as failed switch", done.switchedToId)
            assertEquals("HTTP $code must preserve STREAM_REFUSED", UnconnectedReason.STREAM_REFUSED, done.summaryReason)
            assertEquals(11L, done.attemptId)
            assertEquals(code, done.items.single { it.extensionId == "ext1" }.httpStatus)
            // effectiveDoneScan must keep this failure banner when latestAny is #11 (chosen=null).
            assertEquals(done, ExtensionScan.effectiveDoneScan(done, emptyRetry, blockReason = null))
        }
    }

    @Test
    fun settleSwitchingHandlesTimeoutAndCacheHitPlayerReady() {
        val scanItems = listOf(item("ext1", null, ScanStatus.CONNECTED))
        val switchingItems = listOf(item("ext1", null, ScanStatus.AVAILABLE))

        // 1. ExtStreamCache key helper.
        assertEquals("ext:track_abc", ExtStreamCache.keyForTrack("track_abc"))

        // 2. Cache hit / instant ExoPlayer STATE_READY without PlayAttempt.open.
        val readyDone = ExtensionScan.settleSwitching(
            trackId = "t1",
            scanAttemptId = 20L,
            requestedExtensionId = "ext1",
            scanItems = scanItems,
            switchingItems = switchingItems,
            attemptsNewestFirst = emptyList(),
            localActive = true,
            localTrackId = "t1",
            currentProviderId = "ext1",
            playerReady = true,
        )
        assertEquals("ext1", readyDone.switchedToId)
        assertNull(readyDone.summaryReason)
        assertEquals(20L, readyDone.attemptId)

        // 3. Timeout while not playing on extension -> STREAM_OPEN_FAILED.
        val timeoutFail = ExtensionScan.settleSwitching(
            trackId = "t1",
            scanAttemptId = 20L,
            requestedExtensionId = "ext1",
            scanItems = scanItems,
            switchingItems = switchingItems,
            attemptsNewestFirst = emptyList(),
            localActive = false,
            localTrackId = null,
            currentProviderId = null,
            playerReady = false,
        )
        assertNull(timeoutFail.switchedToId)
        assertEquals(UnconnectedReason.STREAM_OPEN_FAILED, timeoutFail.summaryReason)
        assertEquals(switchingItems, timeoutFail.items)

        // 4. Timeout when playback already succeeded on 2nd-priority extension ext2.
        val timeoutOtherExt = ExtensionScan.settleSwitching(
            trackId = "t1",
            scanAttemptId = 20L,
            requestedExtensionId = "ext1",
            scanItems = scanItems,
            switchingItems = switchingItems,
            attemptsNewestFirst = emptyList(),
            localActive = true,
            localTrackId = "t1",
            currentProviderId = "ext2",
            playerReady = false,
        )
        assertEquals("ext2", timeoutOtherExt.switchedToId)
        assertNull(timeoutOtherExt.summaryReason)
    }

    @Test
    fun settleLaunchFailureHandlesEarlyReturnsFromPausedOrPlaySong() {
        val switchingItems = listOf(item("ext1", null, ScanStatus.AVAILABLE))

        // 1. putPausedOnExtension early return (active remote device) -> REMOTE_DEVICE, not STREAM_OPEN_FAILED.
        val remoteBlocked = ExtensionScan.settleLaunchFailure(
            trackId = "t1",
            scanAttemptId = 30L,
            switchingItems = switchingItems,
            blockReason = UnconnectedReason.REMOTE_DEVICE,
        ) as ExtensionScanState.Done
        assertNull(remoteBlocked.attemptId)
        assertNull(remoteBlocked.switchedToId)
        assertEquals(UnconnectedReason.REMOTE_DEVICE, remoteBlocked.summaryReason)
        assertNull(ExtensionScan.effectiveDoneScan(remoteBlocked, attempt = null, blockReason = null))

        // 2. playSong(preserveScan = true) early return on DataSaver -> DATA_SAVER.
        val dataSaverBlocked = ExtensionScan.settleLaunchFailure(
            trackId = "t1",
            scanAttemptId = 30L,
            switchingItems = switchingItems,
            blockReason = UnconnectedReason.DATA_SAVER,
        ) as ExtensionScanState.Done
        assertNull(dataSaverBlocked.attemptId)
        assertEquals(UnconnectedReason.DATA_SAVER, dataSaverBlocked.summaryReason)

        // 3. playSong(preserveScan = true) non-extension Spotify direct route -> Idle (no false error).
        val directRoute = ExtensionScan.settleLaunchFailure(
            trackId = "t1",
            scanAttemptId = 30L,
            switchingItems = switchingItems,
            blockReason = null,
            staleOrNonExtensionRoute = true,
        )
        assertEquals(ExtensionScanState.Idle, directRoute)

        // 4. Genuine launch failure -> STREAM_OPEN_FAILED.
        val genuineFail = ExtensionScan.settleLaunchFailure(
            trackId = "t1",
            scanAttemptId = 30L,
            switchingItems = switchingItems,
            blockReason = null,
            staleOrNonExtensionRoute = false,
        ) as ExtensionScanState.Done
        assertEquals(30L, genuineFail.attemptId)
        assertEquals(UnconnectedReason.STREAM_OPEN_FAILED, genuineFail.summaryReason)
        assertEquals(switchingItems, genuineFail.items)
    }

    @Test
    fun effectiveDoneScanClearsCancelledBannerWhenSameAttemptStreamOpensOk() {
        val cancelledDuringSwitch = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 40L,
            switchedToId = null,
            summaryReason = null,
            items = listOf(item("qobuz", null, ScanStatus.AVAILABLE)),
            cancelled = true,
        )
        val openedOk = PlayAttempt(
            id = 40L,
            at = 1_000L,
            trackId = "t1",
            title = "Track",
            asked = listOf(PlayAttempt.Ask("qobuz", "found", 50)),
            chosen = "qobuz",
            open = PlayAttempt.Open(ok = true, ms = 110, httpStatus = 200),
        )
        val notOpenedYet = openedOk.copy(open = null)
        val cancelledBeforeWinner = PlayAttempt(
            id = 40L,
            at = 1_000L,
            trackId = "t1",
            title = "Track",
            asked = listOf(PlayAttempt.Ask("qobuz", "not-found", 50)),
            chosen = null,
            fallback = "manual scan cancelled",
        )

        // Stream opened cleanly right after user tapped Cancel -> drop cancelled banner so live connected state shows.
        assertNull(ExtensionScan.effectiveDoneScan(cancelledDuringSwitch, openedOk, blockReason = null))
        // Stream not opened yet or cancelled without winner -> keep cancelled banner.
        assertEquals(cancelledDuringSwitch, ExtensionScan.effectiveDoneScan(cancelledDuringSwitch, notOpenedYet, blockReason = null))
        assertEquals(cancelledDuringSwitch, ExtensionScan.effectiveDoneScan(cancelledDuringSwitch, cancelledBeforeWinner, blockReason = null))
    }
}
