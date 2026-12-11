/**
 * @file ExtensionScan.kt
 * @brief 수동 일괄 확장 오디오 스캔 상태 모델, 24종 미연결 사유 분류기, PlayAttempt 변환 및 동시성 게이트.
 */
package com.music.spotui.extensions

import app.myspoti.extensions.Outcome
import app.myspoti.extensions.PlayAttempt
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Per-extension outcome state during or after an audio source scan. */
enum class ScanStatus {
    RUNNING,
    CONNECTED,
    AVAILABLE,
    UNCONNECTED,
    SKIPPED,
}

/**
 * Exhaustive classification (24 reasons) for why an extension did not supply audio,
 * mapped from real runtime error paths across Extensions, ExtensionAudio, AudioRoute,
 * SongPlayer, LocalPlayer, and OfflineCrypto.
 */
enum class UnconnectedReason {
    // Environment / global blocks (8)
    DATA_SAVER,
    OFFLINE,
    REMOTE_DEVICE,
    CAST_ACTIVE,
    JAM_MEMBER,
    NO_AUDIO_SOURCE_ON,
    NO_ISRC_NOT_READY,
    STARTING,

    // Pre-excluded extensions (6)
    DISABLED,
    BELOW_SPOTIFY,
    INACTIVE,
    COOLDOWN,
    RECENT_MISS,
    NOT_NEEDED,

    // Hook responses / Outcome (8)
    NOT_FOUND,
    SIGN_IN_REQUIRED,
    RATE_LIMITED,
    QUALITY_UNAVAILABLE,
    SERVER_DOWN,
    NETWORK_OR_TIMEOUT,
    BUSY,
    EXTENSION_ERROR,

    // Stream open / playback failures (2)
    STREAM_REFUSED,
    STREAM_OPEN_FAILED,
}

/** One extension's scan or attempt entry, with URLs in [detail] already masked. */
data class ExtensionScanItem(
    val extensionId: String,
    val name: String,
    val orderIndex: Int,
    val status: ScanStatus,
    val reason: UnconnectedReason? = null,
    val elapsedMs: Long = 0L,
    val detail: String? = null,
    val announcedQuality: String? = null,
    val httpStatus: Int? = null,
)

/** Live state of a manual batch audio source scan. */
sealed interface ExtensionScanState {
    data object Idle : ExtensionScanState

    data class Scanning(
        val trackId: String,
        val done: Int,
        val total: Int,
        val items: List<ExtensionScanItem>,
    ) : ExtensionScanState

    data class Switching(
        val trackId: String,
        val attemptId: Long?,
        val extensionId: String,
        val extensionName: String,
        val items: List<ExtensionScanItem>,
    ) : ExtensionScanState

    data class Done(
        val trackId: String,
        val attemptId: Long?,
        val switchedToId: String?,
        val summaryReason: UnconnectedReason?,
        val items: List<ExtensionScanItem>,
        val cancelled: Boolean = false,
        val staleTrack: Boolean = false,
    ) : ExtensionScanState
}

/** Known engine-generated English detail strings that the UI localizes via string resources. */
sealed interface EngineDetail {
    data class CooldownLeft(val reasonKey: String, val seconds: Int) : EngineDetail
    data object NotRunning : EngineDetail
    data object BusyEarlier : EngineDetail
    data object ReportedFailure : EngineDetail
    data object ConflictKept : EngineDetail
    data class ReplacedBy(val extensionId: String) : EngineDetail
    data object FailedRepeatedly : EngineDetail
    data object FaultTurnedOff : EngineDetail
    data object NoDetail : EngineDetail
}

/** Options controlling manual batch audio source scanning. */
data class ManualScanOptions(
    val bypassCooldown: Boolean = true,
    val reprobeInactive: Boolean = true,
    val timeoutMs: Long = Extensions.AUDIO_MS,
    val graceMs: Long = 1_500L,
)

/** Result of evaluating whether a completed manual scan may switch playback. */
enum class ScanApplyDecision {
    APPLY,
    CANCELLED,
    STALE_TRACK,
}

/**
 * Pure JVM single-flight gate with monotonic sequence numbers and track/routeAsk snapshot checks.
 * Used by SongPlayer to prevent duplicate manual scans, honor cancellation, and discard stale results.
 */
class ManualScanGate {
    data class Ticket(val seq: Long, val trackId: String, val routeAsk: Int)

    private val seq = AtomicLong(0L)
    private val active = AtomicReference<Ticket?>(null)
    private val cancelledSeq = AtomicLong(0L)

    /** Starts a new single-flight scan if none is currently active; returns null if already running. */
    fun tryBegin(trackId: String, routeAsk: Int): Ticket? {
        if (trackId.isBlank()) return null
        val next = Ticket(seq.incrementAndGet(), trackId, routeAsk)
        return if (active.compareAndSet(null, next)) next else null
    }

    /** Currently active scan ticket, or null. */
    fun current(): Ticket? = active.get()

    /** Marks the active scan cancelled and releases the single-flight slot. Returns the cancelled ticket if any. */
    fun cancel(): Ticket? {
        val prev = active.getAndSet(null) ?: return null
        cancelledSeq.set(prev.seq)
        return prev
    }

    /** True if [ticket] is still the active, uncancelled scan. */
    fun isActive(ticket: Ticket): Boolean = active.get() == ticket && cancelledSeq.get() != ticket.seq

    /**
     * Checks whether [ticket]'s result may be applied to playback against the current player snapshot.
     * Any mismatch in track id, routeAsk generation, routing state, or global playback block returns [ScanApplyDecision.STALE_TRACK].
     */
    fun decideApply(
        ticket: Ticket,
        currentTrackId: String,
        currentRouteAsk: Int,
        isRouting: Boolean,
        blockReason: UnconnectedReason? = null,
    ): ScanApplyDecision {
        if (!isActive(ticket)) return ScanApplyDecision.CANCELLED
        if (blockReason != null || isRouting || currentTrackId != ticket.trackId || currentRouteAsk != ticket.routeAsk) {
            return ScanApplyDecision.STALE_TRACK
        }
        return ScanApplyDecision.APPLY
    }

    /** Releases the single-flight slot if [ticket] is still active. */
    fun finish(ticket: Ticket) {
        active.compareAndSet(ticket, null)
    }
}

/**
 * Idempotent counter guard used to suppress background `warm()` while a manual scan is running.
 */
class ManualScanHold(private val onRelease: () -> Unit) {
    private val released = AtomicBoolean(false)
    fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/**
 * Representative unconnected summary classifier (pure function, JVM unit-tested).
 */
object UnconnectedSummary {
    private val GLOBAL_ORDER = listOf(
        UnconnectedReason.DATA_SAVER,
        UnconnectedReason.OFFLINE,
        UnconnectedReason.REMOTE_DEVICE,
        UnconnectedReason.CAST_ACTIVE,
        UnconnectedReason.JAM_MEMBER,
        UnconnectedReason.NO_ISRC_NOT_READY,
    )

    private val EXCLUDED_FROM_ACTIVE = setOf(
        UnconnectedReason.DISABLED,
        UnconnectedReason.BELOW_SPOTIFY,
        UnconnectedReason.NOT_NEEDED,
    )

    private val SERVER_OR_NETWORK = setOf(
        UnconnectedReason.SERVER_DOWN,
        UnconnectedReason.NETWORK_OR_TIMEOUT,
    )

    /**
     * Picks the single most informative unconnected reason for [items] (and optional [globalReason]).
     * Returns null when an item is already [ScanStatus.CONNECTED] and no global block overrides it.
     */
    fun pick(
        items: List<ExtensionScanItem>,
        globalReason: UnconnectedReason? = null,
    ): UnconnectedReason? {
        val itemReasons = items.mapNotNull { it.reason }.toSet()
        val allReasons = if (globalReason != null) itemReasons + globalReason else itemReasons

        // 1. Global / environment blocks always take top priority.
        GLOBAL_ORDER.firstOrNull { it in allReasons }?.let { return it }

        // Connected item with no global block means this track is not unconnected.
        if (items.any { it.status == ScanStatus.CONNECTED } && globalReason == null) return null

        // 2. Stream open / playback failure (extension returned a URL, but opening failed).
        if (UnconnectedReason.STREAM_REFUSED in allReasons) return UnconnectedReason.STREAM_REFUSED
        if (UnconnectedReason.STREAM_OPEN_FAILED in allReasons) return UnconnectedReason.STREAM_OPEN_FAILED

        // 3. User action required.
        if (UnconnectedReason.SIGN_IN_REQUIRED in allReasons) return UnconnectedReason.SIGN_IN_REQUIRED
        if (UnconnectedReason.INACTIVE in allReasons) return UnconnectedReason.INACTIVE

        // 4. Server / rate / quality constraints.
        if (UnconnectedReason.RATE_LIMITED in allReasons) return UnconnectedReason.RATE_LIMITED
        if (UnconnectedReason.QUALITY_UNAVAILABLE in allReasons) return UnconnectedReason.QUALITY_UNAVAILABLE
        if (UnconnectedReason.COOLDOWN in allReasons) return UnconnectedReason.COOLDOWN

        // 5. Temporary faults: BUSY > STARTING > all active SERVER_DOWN/NETWORK_OR_TIMEOUT > EXTENSION_ERROR.
        if (UnconnectedReason.BUSY in allReasons) return UnconnectedReason.BUSY
        if (UnconnectedReason.STARTING in allReasons) return UnconnectedReason.STARTING

        val activeItems = items.filter { it.reason !in EXCLUDED_FROM_ACTIVE }
        if (globalReason in SERVER_OR_NETWORK) return globalReason
        if (activeItems.isNotEmpty() && activeItems.all { it.reason in SERVER_OR_NETWORK }) {
            return if (activeItems.any { it.reason == UnconnectedReason.SERVER_DOWN }) {
                UnconnectedReason.SERVER_DOWN
            } else {
                UnconnectedReason.NETWORK_OR_TIMEOUT
            }
        }
        if (UnconnectedReason.EXTENSION_ERROR in allReasons) return UnconnectedReason.EXTENSION_ERROR

        // 6. Ordering / configuration.
        if (activeItems.isEmpty() && UnconnectedReason.BELOW_SPOTIFY in itemReasons &&
            (globalReason == null || globalReason == UnconnectedReason.NO_AUDIO_SOURCE_ON)
        ) {
            return UnconnectedReason.BELOW_SPOTIFY
        }
        if (UnconnectedReason.NO_AUDIO_SOURCE_ON in allReasons) return UnconnectedReason.NO_AUDIO_SOURCE_ON
        if (activeItems.isEmpty() && globalReason == null) {
            return UnconnectedReason.NO_AUDIO_SOURCE_ON
        }

        // 7. Recent miss > final default (NOT_FOUND).
        if (UnconnectedReason.RECENT_MISS in allReasons) return UnconnectedReason.RECENT_MISS
        return UnconnectedReason.NOT_FOUND
    }
}

/**
 * Converters between [PlayAttempt] / [Outcome] and [ExtensionScanItem], preserving [PlayAttempt.maskText].
 */
object ExtensionScan {
    private val REFUSED_HTTP_CODES = setOf(401, 403, 404, 410)
    private val HTTP_CODE_REGEX = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE)
    private val COOLDOWN_LEFT_REGEX = Regex("""^([a-z][a-z\s-]*?),\s*(\d+)\s*s\s*left$""", RegexOption.IGNORE_CASE)
    private val LIVE_GLOBAL_BLOCKS = setOf(
        UnconnectedReason.DATA_SAVER,
        UnconnectedReason.OFFLINE,
        UnconnectedReason.REMOTE_DEVICE,
        UnconnectedReason.CAST_ACTIVE,
        UnconnectedReason.JAM_MEMBER,
    )

    /**
     * Returns true when a completed manual scan should display a brief background Toast:
     * only when no scan sheet is open, and the scan was neither cancelled nor discarded as stale.
     */
    fun shouldShowBackgroundToast(done: ExtensionScanState.Done, uiVisible: Boolean): Boolean =
        !uiVisible && !done.cancelled && !done.staleTrack && (done.switchedToId != null || done.summaryReason != null)

    /**
     * Recognizes known engine-generated English detail strings (cooldown timers, runtime status,
     * auto-disable notes) so the UI can render localized text instead of raw English.
     * Returns null for unknown third-party extension detail strings.
     */
    fun parseEngineDetail(raw: String?): EngineDetail? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val low = text.lowercase()
        COOLDOWN_LEFT_REGEX.matchEntire(text)?.let { m ->
            val key = m.groupValues[1].trim().lowercase()
            val sec = m.groupValues[2].toIntOrNull()
            if (sec != null && key in setOf("rate-limited", "server-down", "network", "network error")) {
                return EngineDetail.CooldownLeft(key, sec)
            }
        }
        return when {
            low == "no detail" -> EngineDetail.NoDetail
            low == "not running" || low.endsWith(" is not running") -> EngineDetail.NotRunning
            low == "busy with earlier calls: not run" || low == "busy with earlier calls" -> EngineDetail.BusyEarlier
            low == "the extension said it failed" -> EngineDetail.ReportedFailure
            low == "kept the extension it conflicts with" -> EngineDetail.ConflictKept
            low.startsWith("replaced by ") -> {
                val id = text.substring(12).trim()
                if (id.isNotEmpty()) EngineDetail.ReplacedBy(id) else null
            }
            low.startsWith("failed 3 times in a row") -> EngineDetail.FailedRepeatedly
            low.startsWith("turned off:") -> EngineDetail.FaultTurnedOff
            else -> null
        }
    }

    /**
     * Returns [done] if it is still the authoritative scan result against [attempt] and live [blockReason],
     * or null when superseded by a newer or failed [attempt] (stream open failure / playback error) or an
     * expired pre-scan global block.
     */
    fun effectiveDoneScan(
        done: ExtensionScanState.Done?,
        attempt: PlayAttempt?,
        blockReason: UnconnectedReason?,
    ): ExtensionScanState.Done? {
        if (done == null || done.staleTrack) return null
        if (done.attemptId == null && done.summaryReason in LIVE_GLOBAL_BLOCKS && blockReason == null) return null
        if (done.cancelled && attempt?.open?.ok == true && attempt.chosen != null) return null
        if (attempt != null && (
                attempt.id != done.attemptId ||
                    attempt.open?.ok == false ||
                    !attempt.error.isNullOrBlank()
                )
        ) {
            return null
        }
        return done
    }

    /**
     * Finds the newest [PlayAttempt] for [trackId] at or after [scanAttemptId] that has recorded
     * either an [PlayAttempt.open] result or a playback [PlayAttempt.error].
     * Covers HTTP 401/403/404/410 stream-refusal retries that create a newer attempt id as well as
     * failed retries whose open failure is written back onto the original attempt.
     */
    fun findSettledAttempt(
        attemptsNewestFirst: List<PlayAttempt>,
        trackId: String,
        scanAttemptId: Long?,
    ): PlayAttempt? = attemptsNewestFirst.firstOrNull { a ->
        a.trackId == trackId &&
            (scanAttemptId == null || a.id >= scanAttemptId) &&
            (a.open != null || !a.error.isNullOrBlank())
    }

    /**
     * Pure settlement function for [ExtensionScanState.Switching] after ExoPlayer either records a
     * settled [PlayAttempt], reaches STATE_READY (e.g. cache hit), triggers Spotify fallback, or
     * times out.
     */
    fun settleSwitching(
        trackId: String,
        scanAttemptId: Long?,
        requestedExtensionId: String?,
        scanItems: List<ExtensionScanItem>,
        switchingItems: List<ExtensionScanItem>,
        attemptsNewestFirst: List<PlayAttempt>,
        localActive: Boolean,
        localTrackId: String?,
        currentProviderId: String?,
        playerReady: Boolean = false,
        fallbackToSpotify: Boolean = false,
        nameOf: (String) -> String = { it },
        excludedItems: List<ExtensionScanItem> = emptyList(),
    ): ExtensionScanState.Done {
        val settledAttempt = findSettledAttempt(attemptsNewestFirst, trackId, scanAttemptId)
        val latestAttempt = attemptsNewestFirst.firstOrNull { a ->
            a.trackId == trackId && (scanAttemptId == null || a.id >= scanAttemptId)
        }
        val openFailed = settledAttempt != null &&
            (settledAttempt.open?.ok == false || !settledAttempt.error.isNullOrBlank())
        val resolvedProviderId = settledAttempt?.chosen ?: currentProviderId ?: requestedExtensionId
        val onExtension = when {
            fallbackToSpotify -> false
            settledAttempt != null -> !openFailed && !resolvedProviderId.isNullOrBlank()
            playerReady -> localActive && localTrackId == trackId && !(currentProviderId ?: requestedExtensionId).isNullOrBlank()
            else -> localActive && localTrackId == trackId && !currentProviderId.isNullOrBlank()
        }
        if (onExtension) {
            val switchedId = settledAttempt?.chosen ?: currentProviderId ?: requestedExtensionId
            val items = when {
                settledAttempt != null && (settledAttempt.id != scanAttemptId || settledAttempt.chosen != requestedExtensionId) ->
                    fromPlayAttempt(settledAttempt, nameOf, excludedItems)
                settledAttempt == null && latestAttempt != null && latestAttempt.chosen == switchedId && switchedId != requestedExtensionId ->
                    fromPlayAttempt(latestAttempt, nameOf, excludedItems)
                else -> scanItems
            }
            return ExtensionScanState.Done(
                trackId = trackId,
                attemptId = settledAttempt?.id ?: latestAttempt?.id ?: scanAttemptId,
                switchedToId = switchedId,
                summaryReason = null,
                items = items,
            )
        }
        if (settledAttempt != null) {
            return ExtensionScanState.Done(
                trackId = trackId,
                attemptId = latestAttempt?.id ?: settledAttempt.id,
                switchedToId = null,
                summaryReason = summaryOf(settledAttempt, nameOf, excludedItems)
                    ?: UnconnectedReason.STREAM_OPEN_FAILED,
                items = fromPlayAttempt(settledAttempt, nameOf, excludedItems),
            )
        }
        val fallbackReason = latestAttempt?.let(::globalReasonOf)
            ?: UnconnectedReason.STREAM_OPEN_FAILED
        return ExtensionScanState.Done(
            trackId = trackId,
            attemptId = latestAttempt?.id ?: scanAttemptId,
            switchedToId = null,
            summaryReason = fallbackReason,
            items = switchingItems,
        )
    }

    /**
     * Pure settlement function when launching playback from [ExtensionScanState.Switching] returns
     * early without starting extension playback (e.g. remote device active in `putPausedOnExtension`,
     * `DataSaver.active` or non-extension Spotify fallback in `playSong`, or stale local track).
     */
    fun settleLaunchFailure(
        trackId: String,
        scanAttemptId: Long?,
        switchingItems: List<ExtensionScanItem>,
        blockReason: UnconnectedReason?,
        staleOrNonExtensionRoute: Boolean = false,
    ): ExtensionScanState = when {
        blockReason != null -> ExtensionScanState.Done(
            trackId = trackId,
            attemptId = null,
            switchedToId = null,
            summaryReason = blockReason,
            items = emptyList(),
        )
        staleOrNonExtensionRoute -> ExtensionScanState.Idle
        else -> ExtensionScanState.Done(
            trackId = trackId,
            attemptId = scanAttemptId,
            switchedToId = null,
            summaryReason = UnconnectedReason.STREAM_OPEN_FAILED,
            items = switchingItems,
        )
    }

    /** Masks any URL query/userInfo/fragment in [text] and normalizes blank strings to null. */
    fun maskDetail(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }?.let(PlayAttempt::maskText)

    /** Formats [Outcome] detail, preserving [Outcome.QualityUnavailable.available] when present. */
    fun detailOf(outcome: Outcome): String? = when (outcome) {
        is Outcome.QualityUnavailable -> listOfNotNull(
            outcome.detail?.trim()?.takeIf { it.isNotEmpty() },
            outcome.available.takeIf { it.isNotEmpty() }?.joinToString(", "),
        ).joinToString(" · ").takeIf { it.isNotEmpty() }?.let(PlayAttempt::maskText)
        else -> maskDetail(outcome.detail)
    }

    /** Maps a live hook [outcome] to an [ExtensionScanItem]. */
    fun itemFromOutcome(
        extensionId: String,
        name: String,
        orderIndex: Int,
        outcome: Outcome,
        elapsedMs: Long,
        announcedQuality: String? = null,
        connected: Boolean = false,
    ): ExtensionScanItem {
        return when (outcome) {
            Outcome.Found -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = if (connected) ScanStatus.CONNECTED else ScanStatus.AVAILABLE,
                reason = null,
                elapsedMs = elapsedMs,
                announcedQuality = announcedQuality,
            )
            Outcome.NotFound -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.NOT_FOUND,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
            is Outcome.SignIn -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.SIGN_IN_REQUIRED,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
            is Outcome.RateLimited -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.RATE_LIMITED,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
            is Outcome.QualityUnavailable -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.QUALITY_UNAVAILABLE,
                elapsedMs = elapsedMs,
                detail = detailOf(outcome),
            )
            is Outcome.ServerDown -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.SERVER_DOWN,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
            is Outcome.Network -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.NETWORK_OR_TIMEOUT,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
            is Outcome.Skipped -> {
                val (status, reason, detail) = classifySkipped(outcome.detail, null)
                ExtensionScanItem(
                    extensionId = extensionId,
                    name = name,
                    orderIndex = orderIndex,
                    status = status,
                    reason = reason,
                    elapsedMs = elapsedMs,
                    detail = detail,
                )
            }
            is Outcome.Bug -> ExtensionScanItem(
                extensionId = extensionId,
                name = name,
                orderIndex = orderIndex,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.EXTENSION_ERROR,
                elapsedMs = elapsedMs,
                detail = maskDetail(outcome.detail),
            )
        }
    }

    /** Converts a recorded [PlayAttempt] into ordered [ExtensionScanItem] entries. */
    fun fromPlayAttempt(
        attempt: PlayAttempt,
        nameOf: (String) -> String = { it },
        extraItems: List<ExtensionScanItem> = emptyList(),
    ): List<ExtensionScanItem> {
        val seen = HashSet<String>()
        val mapped = attempt.asked.mapIndexed { idx, ask ->
            seen.add(ask.extension)
            mapAsk(attempt, ask, idx, nameOf(ask.extension))
        }
        val tail = extraItems.filter { it.extensionId !in seen }.mapIndexed { i, item ->
            item.copy(orderIndex = mapped.size + i)
        }
        return mapped + tail
    }

    /** Extracts a global/fallback-level [UnconnectedReason] from [PlayAttempt.fallback] / [PlayAttempt.open] / [PlayAttempt.error]. */
    fun globalReasonOf(attempt: PlayAttempt): UnconnectedReason? {
        val open = attempt.open
        if (open != null && !open.ok) {
            return if (open.httpStatus in REFUSED_HTTP_CODES) {
                UnconnectedReason.STREAM_REFUSED
            } else {
                UnconnectedReason.STREAM_OPEN_FAILED
            }
        }
        val fb = attempt.fallback?.lowercase().orEmpty()
        if (fb.isNotBlank()) {
            when {
                "data saver" in fb -> return UnconnectedReason.DATA_SAVER
                "offline" in fb -> return UnconnectedReason.OFFLINE
                "another device" in fb || "remote device" in fb -> return UnconnectedReason.REMOTE_DEVICE
                "cast" in fb -> return UnconnectedReason.CAST_ACTIVE
                "jam" in fb -> return UnconnectedReason.JAM_MEMBER
                "no isrc yet" in fb -> return UnconnectedReason.NO_ISRC_NOT_READY
                "still starting" in fb -> return UnconnectedReason.STARTING
                "under a minute ago" in fb || "recent miss" in fb -> return UnconnectedReason.RECENT_MISS
                "address was refused" in fb -> return UnconnectedReason.STREAM_REFUSED
            }
        }
        if (attempt.chosen != null && !attempt.error.isNullOrBlank()) {
            val code = extractHttpStatus(attempt.error)
            return if (code in REFUSED_HTTP_CODES) UnconnectedReason.STREAM_REFUSED else UnconnectedReason.STREAM_OPEN_FAILED
        }
        if (attempt.asked.isEmpty() && "no source to ask" in fb) {
            return UnconnectedReason.NO_AUDIO_SOURCE_ON
        }
        return null
    }

    /** Computes the representative unconnected summary reason for [attempt] (null if connected cleanly). */
    fun summaryOf(
        attempt: PlayAttempt,
        nameOf: (String) -> String = { it },
        extraItems: List<ExtensionScanItem> = emptyList(),
        globalOverride: UnconnectedReason? = null,
    ): UnconnectedReason? {
        val items = fromPlayAttempt(attempt, nameOf, extraItems)
        val global = globalOverride ?: globalReasonOf(attempt)
        if (attempt.chosen != null && global == null && items.any { it.status == ScanStatus.CONNECTED }) {
            return null
        }
        if (attempt.chosen == null && global == null &&
            attempt.fallback?.equals("manual scan cancelled", ignoreCase = true) == true &&
            items.none { it.status == ScanStatus.UNCONNECTED }
        ) {
            return null
        }
        return UnconnectedSummary.pick(items, global)
    }

    private fun mapAsk(
        attempt: PlayAttempt,
        ask: PlayAttempt.Ask,
        index: Int,
        name: String,
    ): ExtensionScanItem {
        val isChosen = attempt.chosen == ask.extension
        if (isChosen) {
            val open = attempt.open
            if (open != null && !open.ok) {
                val refused = open.httpStatus in REFUSED_HTTP_CODES
                return ExtensionScanItem(
                    extensionId = ask.extension,
                    name = name,
                    orderIndex = index,
                    status = ScanStatus.UNCONNECTED,
                    reason = if (refused) UnconnectedReason.STREAM_REFUSED else UnconnectedReason.STREAM_OPEN_FAILED,
                    elapsedMs = ask.ms,
                    detail = maskDetail(open.error),
                    announcedQuality = attempt.announced,
                    httpStatus = open.httpStatus,
                )
            }
            if (!attempt.error.isNullOrBlank()) {
                val code = open?.httpStatus ?: extractHttpStatus(attempt.error)
                val refused = code in REFUSED_HTTP_CODES
                return ExtensionScanItem(
                    extensionId = ask.extension,
                    name = name,
                    orderIndex = index,
                    status = ScanStatus.UNCONNECTED,
                    reason = if (refused) UnconnectedReason.STREAM_REFUSED else UnconnectedReason.STREAM_OPEN_FAILED,
                    elapsedMs = ask.ms,
                    detail = maskDetail(attempt.error),
                    announcedQuality = attempt.announced,
                    httpStatus = code,
                )
            }
            return ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.CONNECTED,
                reason = null,
                elapsedMs = ask.ms,
                detail = maskDetail(ask.detail),
                announcedQuality = attempt.announced,
                httpStatus = open?.httpStatus,
            )
        }

        if (ask.skippedReason != null || ask.outcome == Outcome.Skipped().key) {
            val (status, reason, detail) = classifySkipped(ask.skippedReason, ask.detail)
            return ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = status,
                reason = reason,
                elapsedMs = ask.ms,
                detail = detail,
            )
        }

        val maskedDetail = maskDetail(ask.detail)
        return when (ask.outcome) {
            Outcome.Found.key -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.AVAILABLE,
                reason = null,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            Outcome.NotFound.key -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.NOT_FOUND,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            "sign-in" -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.SIGN_IN_REQUIRED,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            "rate-limited" -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.RATE_LIMITED,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            "quality-unavailable" -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.QUALITY_UNAVAILABLE,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            "server-down" -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.SERVER_DOWN,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            "network" -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.NETWORK_OR_TIMEOUT,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
            else -> ExtensionScanItem(
                extensionId = ask.extension,
                name = name,
                orderIndex = index,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.EXTENSION_ERROR,
                elapsedMs = ask.ms,
                detail = maskedDetail,
            )
        }
    }

    private fun classifySkipped(skippedReason: String?, detail: String?): Triple<ScanStatus, UnconnectedReason, String?> {
        val raw = (skippedReason ?: detail).orEmpty().trim()
        val low = raw.lowercase()
        val maskedExtra = maskDetail(detail)
        return when {
            low.startsWith("disabled:") -> Triple(
                ScanStatus.SKIPPED,
                UnconnectedReason.DISABLED,
                maskDetail(raw.substringAfter(':')),
            )
            low == "disabled" -> Triple(ScanStatus.SKIPPED, UnconnectedReason.DISABLED, maskedExtra)
            low.startsWith("below spotify") || low.startsWith("below-spotify") ->
                Triple(ScanStatus.SKIPPED, UnconnectedReason.BELOW_SPOTIFY, null)
            low.startsWith("inactive:") -> {
                val rest = raw.substringAfter(':').trim().takeUnless { it.equals("no detail", ignoreCase = true) }
                Triple(ScanStatus.SKIPPED, UnconnectedReason.INACTIVE, maskDetail(rest))
            }
            low == "inactive" -> Triple(ScanStatus.SKIPPED, UnconnectedReason.INACTIVE, maskedExtra)
            low.startsWith("set aside:") -> Triple(
                ScanStatus.SKIPPED,
                UnconnectedReason.COOLDOWN,
                maskDetail(raw.substringAfter(':')),
            )
            low.startsWith("cooldown:") -> Triple(
                ScanStatus.SKIPPED,
                UnconnectedReason.COOLDOWN,
                maskDetail(raw.substringAfter(':')),
            )
            low.startsWith("busy:") || low == "busy" -> Triple(
                ScanStatus.UNCONNECTED,
                UnconnectedReason.BUSY,
                maskDetail(raw.substringAfter(':', "").ifBlank { detail }),
            )
            low.startsWith("not needed") -> Triple(ScanStatus.SKIPPED, UnconnectedReason.NOT_NEEDED, null)
            low.startsWith("still starting") || low == "starting" -> Triple(ScanStatus.SKIPPED, UnconnectedReason.STARTING, null)
            low.contains("under a minute") || low.startsWith("recent miss") -> Triple(ScanStatus.SKIPPED, UnconnectedReason.RECENT_MISS, null)
            low.contains("data saver") -> Triple(ScanStatus.SKIPPED, UnconnectedReason.DATA_SAVER, null)
            low.contains("offline") -> Triple(ScanStatus.SKIPPED, UnconnectedReason.OFFLINE, null)
            low.contains("no isrc") -> Triple(ScanStatus.SKIPPED, UnconnectedReason.NO_ISRC_NOT_READY, null)
            low.contains("not running") -> Triple(ScanStatus.UNCONNECTED, UnconnectedReason.EXTENSION_ERROR, maskDetail(raw))
            else -> Triple(ScanStatus.SKIPPED, UnconnectedReason.NOT_NEEDED, maskDetail(raw.ifBlank { detail }))
        }
    }

    private fun extractHttpStatus(text: String?): Int? =
        text?.let { HTTP_CODE_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
}
