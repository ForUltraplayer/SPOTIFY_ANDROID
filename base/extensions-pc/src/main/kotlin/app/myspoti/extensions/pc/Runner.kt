// @file Runner.kt
// @brief The installed extensions, one sandbox each, and the audio sources asked in order, ported from the Android app's Extensions.kt.
package app.myspoti.extensions.pc

import app.myspoti.extensions.Action
import app.myspoti.extensions.Area
import app.myspoti.extensions.AuthRequest
import app.myspoti.extensions.AuthResult
import app.myspoti.extensions.AudioQuery
import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.BasicHttp
import app.myspoti.extensions.Clash
import app.myspoti.extensions.Conflicts
import app.myspoti.extensions.ExtensionBusy
import app.myspoti.extensions.ExtensionException
import app.myspoti.extensions.ExtensionFault
import app.myspoti.extensions.ExtensionPackage
import app.myspoti.extensions.ExtensionRuntime
import app.myspoti.extensions.ExtensionStatus
import app.myspoti.extensions.ExtensionTimeout
import app.myspoti.extensions.Hook
import app.myspoti.extensions.HookBudgets
import app.myspoti.extensions.Host
import app.myspoti.extensions.HttpRequest
import app.myspoti.extensions.HttpResponse
import app.myspoti.extensions.Manifest
import app.myspoti.extensions.Mode
import app.myspoti.extensions.Origin
import app.myspoti.extensions.Outcome
import app.myspoti.extensions.PlayAttempt
import app.myspoti.extensions.PlayAttempts
import app.myspoti.extensions.Setting
import app.myspoti.extensions.SettingSection
import app.myspoti.extensions.Snapshot
import app.myspoti.extensions.SourceCooldown
import app.myspoti.extensions.StatusBook
import app.myspoti.extensions.Storage
import app.myspoti.extensions.TrackInfo
import app.myspoti.extensions.mode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The extensions installed on this PC, under [dir] (`registry.json`, and per extension `<id>/`:
 * `package.zip`, `previous.zip`, `staging.zip`, `storage.json`, `settings.json`, `log.txt`), one
 * sandbox ([ExtensionRuntime]) each for the enabled ones, and the audio sources asked in the user's
 * order, as the Android app's `Extensions` does: the same budgets ([HookBudgets]), outcomes, cooldowns,
 * status probes, recent misses and [PlayAttempt]s, with the same English log lines and notes.
 *
 * What the PC cannot play is never chosen: an answer whose audio needs decrypting (`transform`), a
 * codec or a DASH manifest the request's [Accept] does not take, is passed over for the next source
 * and said in the attempt. Encrypted streams are only taken when `accept.transform` is true and are
 * decrypted inside the runner's loopback media relay.
 *
 * [fetcher]: where packages and the blocked list are downloaded from; [send]: the extensions' own
 * `myspoti.http` requests (already checked by the sandbox); [autoUpdate]: the blocked list and the
 * update check run in the background; [authCommand]: the command that starts the sign-in window
 * (the PC's `webview-auth.ps1`, see [openAuth]), null where there is none.
 */
class Runner(
    val dir: File,
    /** The Myspoti version this engine is: what `minAppVersion` is compared with. */
    val engineVersion: String,
    fetcher: Fetcher = Fetcher.Https,
    private val send: (HttpRequest, String) -> HttpResponse = { r, ua -> BasicHttp.send(r, ua) },
    private val autoUpdate: Boolean = true,
    private val authCommand: List<String>? = null,
) : AutoCloseable {
    companion object {
        const val AUDIO_MS = HookBudgets.AUDIO
        /** How long a source above one that answered is still waited for ([firstInOrderWithin]). */
        const val AUDIO_GRACE_MS = 1_500L
        private const val ONLINE_MS = HookBudgets.ONLINE
        private const val SETTING_MS = HookBudgets.SETTING
        private const val SETTING_PAUSE_MS = 800L
        private const val STATUS_MS = HookBudgets.STATUS
        /** How long a song asked right after start waits for the extensions still loading (then Spotify plays it). */
        private const val START_AUDIO_MS = 5_000L
        /** How old a probe may be: asked again after it, and before a source is asked. */
        private const val STATUS_EVERY_MS = 5 * 60_000L
        private const val SLOW_LOAD_MS = 10_000L
        private const val AUTH_MS = HookBudgets.AUTH
        /** An answer is reused for a replay or the ask when the song starts a while, then asked again (addresses expire). */
        private const val KEEP_MS = 10 * 60_000L
        private const val SCAN_TTL_MS = 5 * 60_000L
        private const val MAX_FINISHED_SCANS = 16
        private const val CANCEL_JOIN_MS = 1_000L
        private val SOURCE_HOOKS = setOf(Hook.AUDIO_SOURCE, Hook.DOWNLOAD_SOURCE)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile var registry = Registry()
        private set

    /** The last failure of each extension, for its page. */
    val errors = ConcurrentHashMap<String, String>()

    private val runtimes = ConcurrentHashMap<String, ExtensionRuntime>()
    private val packages = ConcurrentHashMap<String, ExtensionPackage>()
    private val stores = ConcurrentHashMap<String, FileStore>()
    private val settings = ConcurrentHashMap<String, FileStore>()
    private val logs = ConcurrentHashMap<String, ExtensionLog>()
    private val failures = FailureCounter()
    val updates = Updates(this, fetcher)
    /** The store's indexes, topic search and ratings, as the Android app reads them. */
    val store = ExtensionStore(this)

    /** The last [PlayAttempt]s (20), for the source-choice screen. */
    val attempts = PlayAttempts(capacity = 20)
    private val misses = AudioMisses()
    private val cooldown = SourceCooldown()
    /** The extensions whose source said the user must sign in, with what it said. */
    val signIns = ConcurrentHashMap<String, String>()
    private val health = StatusBook()
    private val busy = ConcurrentHashMap<String, Int>()
    private val probing = ConcurrentHashMap<String, Deferred<Unit>>()
    private val runningSha = ConcurrentHashMap<String, String>()
    private val startLocks = ConcurrentHashMap<String, Any>()
    private val started = CompletableDeferred<Unit>()
    private val settingJobs = ConcurrentHashMap<String, Job>()
    private val isrcs = ConcurrentHashMap<String, String>()

    /**
     * The longest a sign-in window may live before it is ended as "timeout": the page's own [AuthRequest.TIMEOUT_MS]
     * (counted by the window), plus the 10 minutes it may first spend installing the WebView2 runtime, plus a margin.
     */
    @Volatile internal var authHelperMs = AuthRequest.TIMEOUT_MS + 10 * 60_000L + 60_000L
    @Volatile internal var audioGraceMs = AUDIO_GRACE_MS

    @Volatile private var provided: Pair<List<String>, List<String>> = emptyList<String>() to emptyList()

    /** The audio source picked first for this run ([SessionSource]), or null: the saved order. Never saved. */
    @Volatile var sessionSource: String? = null
        private set

    // ── Start ──

    /** Reads the registry and starts the enabled extensions one after the other, in the background. */
    fun init() {
        registry = Registry.read(File(dir, "registry.json")).let { r ->
            if (r.extensions.none { e -> e.rawGrants.any { it.tooBroad } }) r
            else r.extensions.fold(r) { acc, e -> if (e.rawGrants.any { it.tooBroad }) acc.put(e.copy(rawGrants = e.rawGrants.filterNot { it.tooBroad })) else acc }
        }
        // Entries written before the PC kept hooks get them, so the helper can read who gives audio.
        if (registry.extensions.any { it.hooks.isEmpty() }) update { r -> r.copy(extensions = r.extensions.map { e -> if (e.hooks.isEmpty()) manifest(e.id)?.let { e.copy(hooks = hooksOf(it)) } ?: e else e }) }
        updates.readCachedBlocks()
        scope.launch {
            registry.extensions.filter { it.enabled }.forEach { start(it, probe = false) }
            started.complete(Unit)
            refreshProvided()
            probeAll()
            if (autoUpdate) launch { updates.daily() }
        }
        scope.launch {
            while (true) {
                delay(60_000)
                runtimes.forEach { (id, rt) -> if (health.stale(id, STATUS_EVERY_MS)) scope.launch { probe(id, rt) } }
            }
        }
    }

    /** The extensions on at start have all been started (or failed to). */
    val ready: Boolean get() = started.isCompleted

    override fun close() {
        val jobsToCancel = mutableListOf<Job>()
        asking.keys.toList().forEach { asking.remove(it)?.let { j -> jobsToCancel += j } }
        synchronized(scanLock) {
            scans.values.forEach { sj -> sj.job?.let { jobsToCancel += it } }
            activeScanId = null
        }
        jobsToCancel.forEach { it.cancel() }
        authWindows.keys.toList().forEach(::cancelAuth)
        runtimes.keys.toList().forEach { runtimes.remove(it)?.close() }
        scope.cancel()
    }

    // ── Installed extensions ──

    fun manifest(id: String): Manifest? = pkg(id)?.manifest

    fun pkg(id: String): ExtensionPackage? = packages[id] ?: runCatching {
        ExtensionPackage.read(File(dir, "$id/package.zip").readBytes())
    }.getOrNull()?.let { packages.putIfAbsent(id, it) ?: it }

    fun isRunning(id: String) = runtimes.containsKey(id)

    /** What installing [p] would do, weighed against what the user accepted. */
    fun plan(p: ExtensionPackage): InstallPlan {
        val installed = registry.find(p.manifest.id)
        return InstallPlan.of(p.manifest, installed, installed?.let { it.accepted?.toManifest() ?: manifest(it.id) })
    }

    /** What [m] would collide with among the enabled extensions. */
    fun clashes(m: Manifest): List<Clash> = registry.let { r ->
        val enabled = r.byPriority(Area.PLAYBACK.key, r.extensions.filter { it.enabled && it.id != m.id }) { it.id }.mapNotNull { manifest(it.id) }
        Conflicts.clashes(m, enabled, r.active)
    }

    /** Installs (or updates to) [p] with [granted]; its sandbox starts at once. The version it replaces is kept as `previous.zip`. */
    suspend fun install(
        zip: ByteArray, p: ExtensionPackage, granted: Set<String>, source: String,
        clashes: List<Clash> = emptyList(), keepNew: (Clash) -> Boolean = { true }, noticeAccepted: Boolean = true,
        origin: Origin? = null, accepted: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val id = p.manifest.id
        updates.blocked(id, p.sha256)?.let { throw ExtensionException("blocked by Myspoti: ${it.reason.ifBlank { "no reason given" }}") }
        val (e, before) = synchronized(startLocks.getOrPut(id) { Any() }) {
            val before = registry.find(id)
            val beforeManifest = before?.let { manifest(id) }
            stop(id)
            val folder = File(dir, id).apply { mkdirs() }
            val current = File(folder, "package.zip")
            if (before != null && current.isFile && before.sha256 != p.sha256) writeAtomically(File(folder, "previous.zip"), current.readBytes())
            writeAtomically(current, zip)
            File(folder, "staging.zip").delete()
            packages[id] = p
            var startOff = false
            update { r ->
                val (settled, off) = Clashes.apply(r, id, clashes, keepNew)
                startOff = off
                settled.copy(noticeAccepted = if (noticeAccepted) settled.noticeAccepted + id else settled.noticeAccepted)
            }
            clashes.filter { keepNew(it) && it.kind != Clash.Kind.EXCLUSIVE }.forEach { stop(it.otherId); log(it.otherId, "turned off: replaced by $id") }
            val e = InstalledExtension(
                id = id, name = p.manifest.name, version = p.manifest.version, versionCode = p.manifest.versionCode,
                author = p.manifest.author, sha256 = p.sha256, granted = granted, enabled = !startOff,
                disabledReason = if (startOff) "kept the extension it conflicts with" else null,
                installedAt = before?.installedAt ?: System.currentTimeMillis(), source = source,
                origin = origin ?: before?.origin,
                accepted = if (accepted) Snapshot.of(p.manifest, (origin ?: before?.origin)?.repo, p.script, origin ?: before?.origin)
                    else before?.accepted ?: beforeManifest?.let { Snapshot.of(it, before?.origin?.repo) },
                previous = if (before != null && before.sha256 != p.sha256) KeptVersion(before.version, before.versionCode, before.sha256, before.origin) else before?.previous,
                declinedVersionCode = before?.declinedVersionCode ?: 0,
                lastCheck = before?.lastCheck ?: 0,
                rawGrants = (before?.rawGrants.orEmpty() +
                    if (Action.SPOTIFY_RAW.key in granted) p.manifest.declaredWrites() else emptyList()).distinct(),
                hooks = hooksOf(p.manifest),
            )
            update { it.put(e) }
            e to before
        }
        failures.reset(id)
        errors.remove(id)
        log(id, if (before == null) "installed ${p.manifest.version} from $source" else "updated ${before.version} → ${p.manifest.version}")
        start(e)
    }

    suspend fun uninstall(id: String) = withContext(Dispatchers.IO) {
        stop(id)
        update { it.remove(id) }
        packages.remove(id); stores.remove(id); settings.remove(id); logs.remove(id)
        errors.remove(id)
        runningSha.remove(id)
        known.clear()
        File(dir, id).deleteRecursively()
        RunnerLog.line("ext $id: uninstalled")
    }

    suspend fun setEnabled(id: String, on: Boolean, clashes: List<Clash> = emptyList(), keepNew: (Clash) -> Boolean = { true }) = withContext(Dispatchers.IO) {
        val e = registry.find(id) ?: return@withContext
        if (on) {
            updates.blocked(id, e.sha256)?.let { return@withContext disable(id, "blocked by Myspoti: ${it.reason.ifBlank { "no reason given" }}") }
            if (Clashes.apply(registry, id, clashes, keepNew).second) return@withContext
            update { Clashes.apply(it, id, clashes, keepNew).first }
            clashes.filter { keepNew(it) && it.kind != Clash.Kind.EXCLUSIVE }.forEach { stop(it.otherId); log(it.otherId, "turned off: replaced by $id") }
            val now = e.copy(enabled = true, disabledReason = null)
            update { it.put(now) }
            failures.reset(id)
            errors.remove(id)
            start(now)
        } else {
            stop(id)
            update { it.put(e.copy(enabled = false)) }
            log(id, "turned off")
        }
    }

    fun settingValues(id: String): Map<String, String> = settingsOf(id).all()

    /** [json]: the value as JSON text, null to go back to the manifest's default; the extension hears of it once the user pauses. */
    fun setSetting(id: String, key: String, json: String?) {
        val s = settingsOf(id)
        if (json == null) s.remove(key) else s.set(key, json)
        val base = Setting.baseKey(key)
        settingJobs.remove("$id\u0000$base")?.cancel()
        settingJobs["$id\u0000$base"] = scope.launch { delay(SETTING_PAUSE_MS); sendSetting(id, base, pressed = false) }
    }

    /** A button setting was pressed: the extension does what it says. */
    fun pressSetting(id: String, key: String) {
        log(id, "setting $key pressed")
        scope.launch { sendSetting(id, key, pressed = true) }
    }

    private suspend fun sendSetting(id: String, key: String, pressed: Boolean) {
        val rt = runtimes[id]?.takeIf { it.listens(ExtensionRuntime.EVENT_SETTING) } ?: return
        val json = buildJsonObject {
            put("key", JsonPrimitive(key))
            if (pressed) put("pressed", JsonPrimitive(true))
        }.toString()
        runCatching { runInterruptible { rt.emit(ExtensionRuntime.EVENT_SETTING, json, SETTING_MS) } }.onSuccess { recheckAfterEvent(id, rt) }.onFailure { failed(id, it.toString()) }
    }

    fun logLines(id: String): List<String> = logOf(id).lines()

    /** [id]'s own quality setting for playback now ("Quality: FLAC"), or null without one. */
    fun qualityLine(id: String): String? {
        val m = manifest(id) ?: return null
        return runCatching { SectionSettings.qualityLine(m, SettingSection.PLAYBACK, settingsOf(id)::get, false) }.getOrNull()
    }

    fun statusOf(id: String): ExtensionStatus? = health.last(id)

    fun cooldownOf(id: String): String? = cooldown.reason(id)

    // ── The source order ──

    /** The running extensions providing [hook], in the order they are asked (a source: the ones above Spotify only). */
    private fun providing(hook: Hook): List<Pair<String, ExtensionRuntime>> = registry.let { r ->
        val action = hook.action
        val area = (action?.area ?: Area.OTHER).key
        val skip = { id: String -> hook in SOURCE_HOOKS && health.inactive(id) }
        val ordered = if (action?.mode == Mode.ORDERED) line(r, action).takeWhile { it != SPOTIFY_SOURCE }.mapNotNull(r::find)
            else r.byPriority(area, r.extensions) { it.id }
        val all = ordered.mapNotNull { e -> runtimes[e.id]?.takeIf { e.enabled && it.provides(hook) && !skip(e.id) }?.let { e.id to it } }
        if (action == null || action.mode != Mode.EXCLUSIVE) all
        else Conflicts.activeFor(all.map { it.first }, r.active[action.key]).let { one -> all.filter { it.first == one } }
    }

    /** The order the user saved for the audio sources: the extensions giving audio and [SPOTIFY_SOURCE]. */
    fun savedSourceLine(): List<String> = savedLine(registry, Action.AUDIO_SOURCE)

    /** The order the audio sources are asked in now: the saved one, with this session's pick first. */
    fun sourceLine(): List<String> = line(registry, Action.AUDIO_SOURCE)

    private fun savedLine(r: Registry, action: Action): List<String> {
        val ids = r.extensions.filter { action in manifest(it.id)?.actionSet().orEmpty() }.map { it.id }
        return r.bySourceOrder(action.key, Area.AUDIO.key, if (action == Action.AUDIO_SOURCE) ids + SPOTIFY_SOURCE else ids) { it }
    }

    private fun line(r: Registry, action: Action): List<String> {
        val saved = savedLine(r, action)
        if (action != Action.AUDIO_SOURCE) return saved
        return SessionSource.effective(saved, SessionSource.valid(sessionSource, saved) { r.find(it)?.enabled == true })
    }

    /**
     * Saves [order] as the audio sources' order: the ids of [savedSourceLine] in the order given
     * (unknown ids dropped, the ones left out after, in their order before), as moving them one by
     * one in Settings would.
     */
    fun setSourceOrder(order: List<String>) = update { r ->
        val now = savedLine(r, Action.AUDIO_SOURCE)
        val given = order.distinct().filter { it in now }
        r.copy(priority = r.priority + (Action.AUDIO_SOURCE.key to given + now.filter { it !in given }))
    }

    /** The audio sources the source picker offers (Spotify and the extensions on), in the order asked now. */
    fun audioChoices(): List<String> = registry.let { r ->
        SessionSource.choices(savedLine(r, Action.AUDIO_SOURCE), sessionSource) { r.find(it)?.enabled == true }
    }

    /** Puts [id] (an extension or [SPOTIFY_SOURCE]) first for this run; null, or the saved leader: back to the saved order. */
    fun setSessionSource(id: String?) {
        val r = registry
        val lead = id?.let { SessionSource.pick(it, savedLine(r, Action.AUDIO_SOURCE)) { x -> r.find(x)?.enabled == true } }
        if (lead == sessionSource) return
        sessionSource = lead
        RunnerLog.line("audio: ${lead?.let { "$it first for this session" } ?: "back to the order of Settings"}")
        refreshProvided()
    }

    private fun keepSessionSource(r: Registry) {
        val lead = sessionSource ?: return
        if (SessionSource.valid(lead, savedLine(r, Action.AUDIO_SOURCE)) { r.find(it)?.enabled == true } != null) return
        sessionSource = null
        RunnerLog.line("audio: $lead no longer a source, back to the order of Settings")
    }

    /** Who gives audio and downloads changed: the songs none had lately are asked again, the answers kept are dropped. */
    private fun refreshProvided() {
        val now = providing(Hook.AUDIO_SOURCE).map { it.first } to providing(Hook.DOWNLOAD_SOURCE).map { it.first }
        if (now == provided) return
        provided = now
        misses.clear()
        known.clear()
        RunnerLog.line("ext: sources now: audio ${now.first.ifEmpty { "none" }}, downloads ${now.second.ifEmpty { "none" }}")
    }

    // ── Audio ──

    /** What an audio ask gave: the [stream] to play (null: Spotify plays), its [attempt] and, without one, why ([reason], a key). */
    class AudioResult(val stream: AudioStream?, val attempt: Long, val reason: String? = null, val expiresAt: Long? = null)

    private class Known(val stream: AudioStream, val attempt: Long, val at: Long = System.currentTimeMillis()) {
        val expiresAt get() = at + stream.keepMs(KEEP_MS)
        val fresh get() = System.currentTimeMillis() < expiresAt
    }
    private val known = ConcurrentHashMap<String, Known>()
    private val asking = ConcurrentHashMap<String, Deferred<AudioResult>>()

    private class ScanJob(
        @Volatile var snapshot: ScanSnapshot,
        @Volatile var job: Job? = null,
        @Volatile var finishedAt: Long = 0L,
    )

    private val scanLock = Any()
    private val scanRandom = SecureRandom()
    private val scans = LinkedHashMap<String, ScanJob>()
    private var activeScanId: String? = null

    private data class LookupOptions(
        val ahead: Boolean = false,
        val reprobeInactive: Boolean = false,
        val bypassCooldown: Boolean = false,
        val recordMiss: Boolean = true,
        val timeoutMs: Long = AUDIO_MS,
        val graceMs: Long = AUDIO_GRACE_MS,
        val labelSuffix: String = "",
    )

    private interface LookupObserver {
        fun onClassified(total: Int, items: List<ScanItem>) {}
        fun onProbing(ids: Set<String>) {}
        fun onChecking(ids: Set<String>) {}
        fun onItemSettled(item: ScanItem, completed: Int) {}
        fun onCommit(
            winnerId: String?,
            finalItems: List<ScanItem>,
            total: Int,
            result: () -> AudioResult,
        ): AudioResult? = result()
    }

    private object NoopObserver : LookupObserver

    /**
     * [track]'s audio, as the Android player's data source resolves it (ExtensionAudio.resolve): an
     * answer kept for the song (asked ahead a moment ago) is played as given; an ask out for it is
     * waited for; else the sources are asked ([audio]).
     * [again]: its address was refused, every source is asked anew. [refresh]: the person asked for a
     * manual re-scan ("Search again" in playback details): cancels any prior lookup/scan, forgets
     * recent misses, force re-probes inactive sources, and bypasses cooldowns.
     */
    suspend fun resolve(track: TrackInfo, accept: Accept, ahead: Boolean = false, again: Boolean = false, refresh: Boolean = false): AudioResult {
        val key = track.id
        if (refresh) {
            cancelPrior(key, cancelActiveScan = true)
            known.remove(key)
            misses.forget(key)
            val mine = scope.async(start = CoroutineStart.LAZY) {
                scanAudioInternal(track, accept)
            }
            asking[key] = mine
            mine.invokeOnCompletion { asking.remove(key, mine) }
            mine.start()
            return awaitAsking(mine)
        }
        if (again) {
            cancelPrior(key, cancelActiveScan = false)
            known.remove(key)
            noteAttempt(key) { it.copy(fallback = "asked the extensions again: its address was refused (expired or gone)") }
        }
        known[key]?.takeIf { it.fresh && accept.refusal(it.stream) == null }?.let { return AudioResult(it.stream, it.attempt, expiresAt = it.expiresAt) }
        if (!again) {
            asking[key]?.let { pending ->
                val waited = try {
                    withTimeoutOrNull(AUDIO_MS) { pending.await() }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                waited?.takeIf { it.stream != null && accept.refusal(it.stream) == null }?.let { return it }
            }
        }
        val mine = scope.async(start = CoroutineStart.LAZY) {
            audio(track, accept, ahead = ahead)
        }
        asking[key] = mine
        mine.invokeOnCompletion { asking.remove(key, mine) }
        mine.start()
        return awaitAsking(mine)
    }

    private suspend fun awaitAsking(task: Deferred<AudioResult>): AudioResult = try {
        task.await()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        AudioResult(null, -1, "canceled")
    }

    /**
     * Where [track]'s audio is, from the first extension (in the order) that knows and gives what
     * the PC plays. [ahead]: asked before the song plays (the extension is told). One [PlayAttempt].
     */
    suspend fun audio(track: TrackInfo, accept: Accept, timeoutMs: Long = AUDIO_MS, ahead: Boolean = false, graceMs: Long = audioGraceMs): AudioResult =
        executeAudioLookup(
            track = track,
            accept = accept,
            opts = LookupOptions(
                ahead = ahead,
                reprobeInactive = false,
                bypassCooldown = false,
                recordMiss = true,
                timeoutMs = timeoutMs,
                graceMs = graceMs,
            ),
            observer = NoopObserver,
        )

    /**
     * Manual batch audio source scan for [track]: cancels prior in-flight lookups or scans, forgets
     * recent misses and cached audio, force re-probes inactive extensions above Spotify, bypasses
     * cooldowns, records disabled and below-Spotify entries in order, and uses [firstInOrderWithin].
     */
    suspend fun scanAudio(
        track: TrackInfo,
        accept: Accept = Accept.DEFAULT,
        timeoutMs: Long = AUDIO_MS,
        graceMs: Long = audioGraceMs,
    ): AudioResult {
        cancelPrior(track.id, cancelActiveScan = true)
        known.remove(track.id)
        misses.forget(track.id)
        return scanAudioInternal(track, accept, timeoutMs, graceMs)
    }

    private suspend fun scanAudioInternal(
        track: TrackInfo,
        accept: Accept,
        timeoutMs: Long = AUDIO_MS,
        graceMs: Long = audioGraceMs,
    ): AudioResult = executeAudioLookup(
        track = track,
        accept = accept,
        opts = LookupOptions(
            ahead = false,
            reprobeInactive = true,
            bypassCooldown = true,
            recordMiss = false,
            timeoutMs = timeoutMs,
            graceMs = graceMs,
            labelSuffix = " (manual scan)",
        ),
        observer = NoopObserver,
    )

    /**
     * Starts an asynchronous manual scan job for [track], immediately cancelling any prior active
     * manual scan and any in-flight lookup for [track.id], and returns the initial snapshot.
     */
    fun startScan(
        track: TrackInfo,
        accept: Accept = Accept.DEFAULT,
        timeoutMs: Long = AUDIO_MS,
        graceMs: Long = audioGraceMs,
    ): ScanSnapshot = launchScan(track) { observer ->
        executeAudioLookup(
            track = track,
            accept = accept,
            opts = LookupOptions(
                ahead = false,
                reprobeInactive = true,
                bypassCooldown = true,
                recordMiss = false,
                timeoutMs = timeoutMs,
                graceMs = graceMs,
                labelSuffix = " (manual scan)",
            ),
            observer = observer,
        )
    }

    internal fun startScan(track: TrackInfo, lookup: suspend () -> AudioResult): ScanSnapshot =
        launchScan(track) { lookup() }

    private fun launchScan(
        track: TrackInfo,
        lookup: suspend (LookupObserver) -> AudioResult,
    ): ScanSnapshot {
        val (initialTotal, initialItems) = buildInitialScanItems()
        val priorJobs = mutableListOf<Job>()
        val scanId = ByteArray(12).also(scanRandom::nextBytes).let {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it)
        }
        val initial = ScanSnapshot(
            scanId = scanId,
            trackId = track.id,
            status = ScanStatus.RUNNING,
            total = initialTotal,
            completed = 0,
            items = initialItems,
        )
        val job: Job
        synchronized(scanLock) {
            val now = System.currentTimeMillis()
            pruneFinishedScansLocked(now)
            cancelActiveScanLocked(now)?.let { priorJobs += it }
            asking.remove(track.id)?.let { priorJobs += it }
            val sj = ScanJob(initial)
            scans[scanId] = sj
            activeScanId = scanId
            job = scope.launch(start = CoroutineStart.LAZY) {
                runScanJob(scanId, track, priorJobs.toList(), lookup)
            }
            sj.job = job
        }
        priorJobs.forEach { it.cancel() }
        job.start()
        return initial
    }

    /** Current immutable snapshot for [scanId], or null if unknown or evicted. */
    fun scanStatus(scanId: String): ScanSnapshot? = synchronized(scanLock) {
        pruneFinishedScansLocked(System.currentTimeMillis())
        scans[scanId]?.snapshot
    }

    /**
     * Cancels [scanId] if still running (idempotent when already canceled, preserves completed
     * state when already done). Returns null if [scanId] is unknown or evicted.
     */
    fun cancelScan(scanId: String): ScanSnapshot? {
        val (snapshot, jobToCancel) = synchronized(scanLock) {
            val now = System.currentTimeMillis()
            pruneFinishedScansLocked(now)
            val sj = scans[scanId] ?: return null
            if (sj.snapshot.status != ScanStatus.RUNNING) {
                return sj.snapshot
            }
            val canceled = sj.snapshot.copy(
                status = ScanStatus.CANCELED,
                found = false,
                audioResult = null,
                attempt = null,
                reason = "canceled",
                error = null,
            )
            sj.snapshot = canceled
            sj.finishedAt = now
            if (activeScanId == scanId) activeScanId = null
            pruneFinishedScansLocked(now)
            canceled to sj.job
        }
        jobToCancel?.cancel()
        return snapshot
    }

    private fun buildInitialScanItems(): Pair<Int, List<ScanItem>> {
        val r = registry
        val ordered = line(r, Action.AUDIO_SOURCE)
        val spotifyIdx = ordered.indexOf(SPOTIFY_SOURCE).let { if (it < 0) ordered.size else it }
        val items = mutableListOf<ScanItem>()
        var total = 0
        ordered.forEachIndexed { rawIdx, id ->
            if (id == SPOTIFY_SOURCE) return@forEachIndexed
            val ext = r.find(id) ?: return@forEachIndexed
            val aboveSpotify = rawIdx < spotifyIdx
            when {
                !ext.enabled -> {
                    val why = ext.disabledReason?.let { "disabled: $it" } ?: "disabled"
                    items += ScanItem(ext.id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = PlayAttempt.maskText(why))
                }
                !aboveSpotify -> {
                    items += ScanItem(ext.id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = "below Spotify")
                }
                else -> {
                    val rt = runtimes[ext.id]
                    when {
                        rt == null && started.isCompleted -> {
                            items += ScanItem(ext.id, ext.name, state = "failed", outcome = Outcome.Bug().key, detail = "not running")
                        }
                        rt != null && !rt.provides(Hook.AUDIO_SOURCE) -> {}
                        else -> {
                            total++
                            val st = if (rt != null && health.inactive(ext.id)) "probing" else "pending"
                            items += ScanItem(ext.id, ext.name, state = st)
                        }
                    }
                }
            }
        }
        return total to items
    }

    private suspend fun runScanJob(
        scanId: String,
        track: TrackInfo,
        priorJobs: List<Job>,
        lookup: suspend (LookupObserver) -> AudioResult,
    ) {
        try {
            if (priorJobs.isNotEmpty()) {
                withTimeoutOrNull(CANCEL_JOIN_MS) {
                    priorJobs.forEach { runCatching { it.join() } }
                }
            }
            currentCoroutineContext().ensureActive()
            known.remove(track.id)
            misses.forget(track.id)
            val observer = object : LookupObserver {
                override fun onClassified(total: Int, items: List<ScanItem>) {
                    updateRunningScan(scanId) { it.copy(total = total, items = items) }
                }

                override fun onProbing(ids: Set<String>) {
                    updateRunningScan(scanId) { snap ->
                        snap.copy(items = snap.items.map { item -> if (item.id in ids) item.copy(state = "probing") else item })
                    }
                }

                override fun onChecking(ids: Set<String>) {
                    updateRunningScan(scanId) { snap ->
                        snap.copy(items = snap.items.map { item -> if (item.id in ids) item.copy(state = "checking") else item })
                    }
                }

                override fun onItemSettled(item: ScanItem, completed: Int) {
                    updateRunningScan(scanId) { snap ->
                        snap.copy(
                            completed = completed.coerceAtMost(snap.total),
                            items = snap.items.map { cur -> if (cur.id == item.id) item else cur },
                        )
                    }
                }

                override fun onCommit(
                    winnerId: String?,
                    finalItems: List<ScanItem>,
                    total: Int,
                    result: () -> AudioResult,
                ): AudioResult? = synchronized(scanLock) {
                    val sj = scans[scanId] ?: return null
                    if (sj.snapshot.status != ScanStatus.RUNNING) return null
                    val res = result()
                    val attempt = attempts.find(res.attempt)
                    val found = res.stream != null
                    val now = System.currentTimeMillis()
                    sj.snapshot = ScanSnapshot(
                        scanId = scanId,
                        trackId = track.id,
                        status = ScanStatus.DONE,
                        total = total,
                        completed = total,
                        items = finalItems,
                        found = found,
                        audioResult = if (found) res else null,
                        attempt = attempt,
                        reason = if (found) null else (res.reason ?: "not-found"),
                        error = null,
                    )
                    sj.finishedAt = now
                    if (activeScanId == scanId) activeScanId = null
                    pruneFinishedScansLocked(now)
                    res
                }
            }
            lookup(observer)
        } catch (e: CancellationException) {
            markScanCanceled(scanId)
            throw e
        } catch (t: Throwable) {
            val masked = (t.message ?: t.javaClass.simpleName).let(PlayAttempt::maskText)
            RunnerLog.line("audio: scan $scanId failed: ${t.javaClass.simpleName}: $masked")
            synchronized(scanLock) {
                val sj = scans[scanId]
                if (sj != null && sj.snapshot.status == ScanStatus.RUNNING) {
                    val now = System.currentTimeMillis()
                    sj.snapshot = sj.snapshot.copy(
                        status = ScanStatus.DONE,
                        found = false,
                        audioResult = null,
                        attempt = null,
                        reason = "error",
                        error = masked,
                    )
                    sj.finishedAt = now
                    if (activeScanId == scanId) activeScanId = null
                    pruneFinishedScansLocked(now)
                }
            }
        }
    }

    private fun updateRunningScan(scanId: String, change: (ScanSnapshot) -> ScanSnapshot) {
        synchronized(scanLock) {
            val sj = scans[scanId] ?: return
            if (sj.snapshot.status != ScanStatus.RUNNING) return
            sj.snapshot = change(sj.snapshot)
        }
    }

    private fun markScanCanceled(scanId: String) {
        synchronized(scanLock) {
            val sj = scans[scanId] ?: return
            if (sj.snapshot.status != ScanStatus.RUNNING) return
            val now = System.currentTimeMillis()
            sj.snapshot = sj.snapshot.copy(
                status = ScanStatus.CANCELED,
                found = false,
                audioResult = null,
                attempt = null,
                reason = "canceled",
                error = null,
            )
            sj.finishedAt = now
            if (activeScanId == scanId) activeScanId = null
            pruneFinishedScansLocked(now)
        }
    }

    private fun cancelActiveScanLocked(now: Long): Job? {
        val prevId = activeScanId ?: return null
        activeScanId = null
        val prev = scans[prevId] ?: return null
        if (prev.snapshot.status != ScanStatus.RUNNING) return null
        prev.snapshot = prev.snapshot.copy(
            status = ScanStatus.CANCELED,
            found = false,
            audioResult = null,
            attempt = null,
            reason = "canceled",
            error = null,
        )
        prev.finishedAt = now
        return prev.job
    }

    private fun pruneFinishedScansLocked(now: Long) {
        val it = scans.entries.iterator()
        while (it.hasNext()) {
            val sj = it.next().value
            if (sj.snapshot.status != ScanStatus.RUNNING && now - sj.finishedAt > SCAN_TTL_MS) {
                it.remove()
            }
        }
        val finished = scans.entries.filter { it.value.snapshot.status != ScanStatus.RUNNING }
        if (finished.size > MAX_FINISHED_SCANS) {
            finished.sortedBy { it.value.finishedAt }
                .take(finished.size - MAX_FINISHED_SCANS)
                .forEach { scans.remove(it.key) }
        }
    }

    private suspend fun cancelPrior(trackId: String, cancelActiveScan: Boolean) {
        val jobs = mutableListOf<Job>()
        asking.remove(trackId)?.let { jobs += it }
        if (cancelActiveScan) {
            synchronized(scanLock) {
                cancelActiveScanLocked(System.currentTimeMillis())
            }?.let { jobs += it }
        }
        if (jobs.isEmpty()) return
        jobs.forEach { it.cancel() }
        withTimeoutOrNull(CANCEL_JOIN_MS) {
            jobs.forEach { runCatching { it.join() } }
        }
    }

    private suspend fun executeAudioLookup(
        track: TrackInfo,
        accept: Accept,
        opts: LookupOptions,
        observer: LookupObserver,
    ): AudioResult {
        if (opts.recordMiss && misses.skips(track.id, opts.ahead)) {
            RunnerLog.line("audio: ${track.title}${if (opts.ahead) " (ahead)" else ""} not asked again: no extension had it under a minute ago")
            return observer.onCommit(null, emptyList(), 0) {
                val attempt = attempts.record(track.id, track.title, opts.ahead) {
                    it.copy(fallback = "Spotify: no extension had it under a minute ago, not asked again")
                }
                AudioResult(null, attempt, "missed-lately")
            } ?: AudioResult(null, -1, "canceled")
        }
        if (!started.isCompleted) {
            val t0 = System.currentTimeMillis()
            val loaded = withTimeoutOrNull(START_AUDIO_MS) { started.await() } != null
            RunnerLog.line("audio: extensions not loaded yet, waited ${System.currentTimeMillis() - t0} ms${if (loaded) "" else " (still loading)"}")
        }
        currentCoroutineContext().ensureActive()

        val r = registry
        val ordered = line(r, Action.AUDIO_SOURCE)
        val spotifyIdx = ordered.indexOf(SPOTIFY_SOURCE).let { if (it < 0) ordered.size else it }
        data class Entry(val orderIndex: Int, val ext: InstalledExtension, val aboveSpotify: Boolean)
        val entries = mutableListOf<Entry>()
        ordered.forEachIndexed { rawIdx, id ->
            if (id == SPOTIFY_SOURCE) return@forEachIndexed
            val ext = r.find(id) ?: return@forEachIndexed
            entries += Entry(entries.size, ext, rawIdx < spotifyIdx)
        }

        val preAsks = ConcurrentHashMap<String, PlayAttempt.Ask>()
        val itemMap = ConcurrentHashMap<String, ScanItem>()
        val candidates = mutableListOf<Pair<InstalledExtension, ExtensionRuntime>>()

        for (e in entries) {
            val ext = e.ext
            when {
                !ext.enabled -> {
                    val why = ext.disabledReason?.let { "disabled: $it" } ?: "disabled"
                    preAsks[ext.id] = PlayAttempt.Ask(ext.id, Outcome.Skipped().key, 0, skippedReason = why)
                    itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = PlayAttempt.maskText(why))
                }
                !e.aboveSpotify -> {
                    preAsks[ext.id] = PlayAttempt.Ask(ext.id, Outcome.Skipped().key, 0, skippedReason = "below Spotify")
                    itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = "below Spotify")
                }
                else -> {
                    val rt = runtimes[ext.id]
                    when {
                        rt == null && !started.isCompleted -> {
                            preAsks[ext.id] = PlayAttempt.Ask(ext.id, Outcome.Skipped().key, 0, skippedReason = "still starting")
                            itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = "still starting")
                        }
                        rt == null -> {
                            preAsks[ext.id] = PlayAttempt.Ask(ext.id, Outcome.Bug().key, 0, detail = "not running")
                            itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "failed", outcome = Outcome.Bug().key, detail = "not running")
                        }
                        rt.provides(Hook.AUDIO_SOURCE) -> {
                            candidates += ext to rt
                            itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "pending")
                        }
                    }
                }
            }
        }

        fun orderedItems(): List<ScanItem> = entries.mapNotNull { itemMap[it.ext.id] }

        if (candidates.isEmpty()) {
            val allAsks = entries.mapNotNull { preAsks[it.ext.id] }
            val reason = noSourceReason(allAsks)
            return observer.onCommit(null, orderedItems(), 0) {
                val attempt = attempts.record(track.id, track.title, opts.ahead) {
                    it.copy(asked = allAsks, fallback = "Spotify: no source to ask")
                }
                AudioResult(null, attempt, reason)
            } ?: AudioResult(null, -1, "canceled")
        }

        observer.onClassified(candidates.size, orderedItems())

        if (opts.reprobeInactive) {
            val inactiveOnes = candidates.filter { (ext, _) -> health.inactive(ext.id) }
            if (inactiveOnes.isNotEmpty()) {
                val probingIds = inactiveOnes.map { it.first.id }.toSet()
                inactiveOnes.forEach { (ext, _) -> itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "probing") }
                observer.onProbing(probingIds)
                withTimeoutOrNull(STATUS_MS + 500) {
                    coroutineScope {
                        inactiveOnes.map { (ext, rt) -> async { forceProbe(ext.id, rt) } }.forEach { it.await() }
                    }
                }
            }
        } else {
            probeStale(Hook.AUDIO_SOURCE)
        }
        currentCoroutineContext().ensureActive()

        val completed = AtomicInteger(0)
        val toAsk = mutableListOf<Pair<InstalledExtension, ExtensionRuntime>>()
        for (c in candidates) {
            val (ext, _) = c
            val id = ext.id
            if (health.inactive(id)) {
                val detail = health.last(id)?.detail
                val why = "inactive: ${detail ?: "no detail"}"
                RunnerLog.line("audio: $id skipped ($why)")
                preAsks[id] = PlayAttempt.Ask(id, Outcome.Skipped().key, 0, skippedReason = why)
                val item = ScanItem(id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = PlayAttempt.maskText(why))
                itemMap[id] = item
                observer.onItemSettled(item, completed.incrementAndGet())
                continue
            }
            if (!opts.bypassCooldown) {
                val cd = cooldown.reason(id)
                if (cd != null) {
                    val why = "set aside: $cd"
                    RunnerLog.line("audio: $id skipped ($why)")
                    preAsks[id] = PlayAttempt.Ask(id, Outcome.Skipped().key, 0, skippedReason = why)
                    val item = ScanItem(id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = PlayAttempt.maskText(why))
                    itemMap[id] = item
                    observer.onItemSettled(item, completed.incrementAndGet())
                    continue
                }
            }
            toAsk += c
        }

        if (toAsk.isEmpty()) {
            val allAsks = entries.mapNotNull { preAsks[it.ext.id] }
            val reason = noSourceReason(allAsks)
            return observer.onCommit(null, orderedItems(), candidates.size) {
                val attempt = attempts.record(track.id, track.title, opts.ahead) {
                    it.copy(asked = allAsks, fallback = "Spotify: no source to ask")
                }
                AudioResult(null, attempt, reason)
            } ?: AudioResult(null, -1, "canceled")
        }

        val checkingIds = toAsk.map { it.first.id }.toSet()
        toAsk.forEach { (ext, _) -> itemMap[ext.id] = ScanItem(ext.id, ext.name, state = "checking") }
        observer.onChecking(checkingIds)

        val input = AudioQuery.toJson(withIsrc(track), opts.ahead)
        val label = "${track.title}${if (opts.ahead) " (ahead)" else ""}${opts.labelSuffix}"
        RunnerLog.line("audio: asked ${toAsk.joinToString { it.first.id }} for $label")
        val t0 = System.currentTimeMillis()
        val answers = ConcurrentHashMap<String, PlayAttempt.Ask>()
        val unplayable = ConcurrentHashMap.newKeySet<String>()
        val found = firstInOrderWithin(toAsk, opts.graceMs) { (ext, rt) ->
            val id = ext.id
            val a = ask(id, rt, Hook.AUDIO_SOURCE, input, opts.timeoutMs, AudioStream::parse)
            val refusal = a.value?.let(accept::refusal)
            if (refusal != null) {
                unplayable += id
                log(id, "audio for ${track.title} passed over: $refusal")
            }
            val outcomeKey = if (refusal != null) Outcome.Skipped().key else a.outcome.key
            val detail = refusal ?: detailOf(a.outcome)
            answers[id] = PlayAttempt.Ask(id, outcomeKey, a.ms, detail = detail)
            val playable = a.value?.takeIf { refusal == null }
            val state = when {
                playable != null -> "ok"
                refusal != null || a.outcome is Outcome.Skipped -> "skipped"
                else -> "failed"
            }
            val item = ScanItem(
                id = id,
                name = ext.name,
                state = state,
                outcome = outcomeKey,
                detail = detail?.let(PlayAttempt::maskText),
                ms = a.ms,
                format = playable?.let { it.qualityLabel() ?: Accept.formatOf(it) },
                chosen = false,
            )
            itemMap[id] = item
            observer.onItemSettled(item, completed.incrementAndGet())
            playable
        }
        currentCoroutineContext().ensureActive()

        val ms = System.currentTimeMillis() - t0
        toAsk.forEach { (ext, _) ->
            val id = ext.id
            if (!answers.containsKey(id)) {
                val why = "not needed: another source answered first"
                answers[id] = PlayAttempt.Ask(id, Outcome.Skipped().key, ms, skippedReason = why)
                itemMap[id] = ScanItem(id, ext.name, state = "skipped", outcome = Outcome.Skipped().key, detail = why, ms = ms)
            }
        }
        val allAsks = entries.mapNotNull { preAsks[it.ext.id] ?: answers[it.ext.id] }
        if (found == null) {
            RunnerLog.line("audio: no extension had $label ($ms ms)")
            val reason = if (unplayable.isNotEmpty()) "not-playable" else "not-found"
            return observer.onCommit(null, orderedItems(), candidates.size) {
                if (opts.recordMiss) misses.record(track.id, opts.ahead)
                val attempt = attempts.record(track.id, track.title, opts.ahead) {
                    it.copy(asked = allAsks, fallback = "Spotify: no extension had it")
                }
                AudioResult(null, attempt, reason)
            } ?: AudioResult(null, -1, "canceled")
        }
        val (winner, stream) = found
        val winId = winner.first.id
        itemMap[winId] = itemMap[winId]?.copy(chosen = true) ?: ScanItem(
            id = winId,
            name = winner.first.name,
            state = "ok",
            outcome = Outcome.Found.key,
            ms = ms,
            format = stream.qualityLabel() ?: Accept.formatOf(stream),
            chosen = true,
        )
        return observer.onCommit(winId, orderedItems(), candidates.size) {
            misses.forget(track.id)
            log(winId, "audio for ${track.title} ($ms ms${opts.labelSuffix})")
            val attempt = attempts.record(track.id, track.title, opts.ahead) {
                it.copy(asked = allAsks, chosen = winId, announced = stream.qualityLabel(), sourceQuality = qualityLine(winId))
            }
            val resolved = stream.copy(providerId = winId)
            val kept = Known(resolved, attempt).also { known[track.id] = it }
            AudioResult(resolved, attempt, expiresAt = kept.expiresAt)
        } ?: AudioResult(null, -1, "canceled")
    }

    private fun noSourceReason(asks: List<PlayAttempt.Ask>): String = when {
        asks.any { it.skippedReason?.startsWith("inactive:") == true } -> "inactive"
        asks.any { it.skippedReason?.startsWith("set aside:") == true } -> "set-aside"
        asks.any { it.skippedReason == "still starting" } -> "starting"
        asks.any { it.outcome == Outcome.Bug().key } -> "not-available"
        asks.any { it.skippedReason == "below Spotify" } -> "spotify-first"
        else -> "no-source"
    }

    private fun detailOf(outcome: Outcome): String? = when (outcome) {
        is Outcome.QualityUnavailable -> listOfNotNull(
            outcome.detail?.trim()?.takeIf { it.isNotEmpty() },
            outcome.available.takeIf { it.isNotEmpty() }?.joinToString(", "),
        ).joinToString(" · ").takeIf { it.isNotEmpty() }?.let(PlayAttempt::maskText)
        else -> outcome.detail?.trim()?.takeIf { it.isNotEmpty() }?.let(PlayAttempt::maskText)
    }

    /**
     * [track]'s audio from the audio source [id] alone, whatever the order: the one picked in the
     * source picker, asked while the song goes on where it plays; one [PlayAttempt] of its own.
     * Waits for startup, cancels prior lookups/scans, force re-probes if inactive, and bypasses cooldown.
     */
    suspend fun audioFrom(id: String, track: TrackInfo, accept: Accept): AudioResult {
        cancelPrior(track.id, cancelActiveScan = true)
        if (!started.isCompleted) {
            val t0 = System.currentTimeMillis()
            val loaded = withTimeoutOrNull(START_AUDIO_MS) { started.await() } != null
            RunnerLog.line("audio: extensions not loaded yet for $id, waited ${System.currentTimeMillis() - t0} ms${if (loaded) "" else " (still loading)"}")
        }
        currentCoroutineContext().ensureActive()
        val ext = registry.find(id)
        val rt = runtimes[id]?.takeIf { ext?.enabled == true && it.provides(Hook.AUDIO_SOURCE) }
        val picked = "picked in the player for this session"
        if (rt == null) {
            val why = when {
                ext != null && !ext.enabled -> ext.disabledReason?.let { "disabled: $it" } ?: "disabled"
                !started.isCompleted -> "still starting"
                else -> "not a running audio source"
            }
            val attempt = attempts.record(track.id, track.title) {
                it.copy(
                    asked = listOf(PlayAttempt.Ask(id, Outcome.Skipped().key, 0, skippedReason = why)),
                    fallback = "the song goes on where it played",
                )
            }
            return AudioResult(null, attempt, if (!started.isCompleted) "starting" else "not-available")
        }
        if (health.inactive(id)) {
            withTimeoutOrNull(STATUS_MS + 500) { forceProbe(id, rt) }
            currentCoroutineContext().ensureActive()
            if (health.inactive(id)) {
                val why = "inactive: ${health.last(id)?.detail ?: "no detail"}"
                val attempt = attempts.record(track.id, track.title) {
                    it.copy(
                        asked = listOf(PlayAttempt.Ask(id, Outcome.Skipped().key, 0, skippedReason = why)),
                        fallback = "the song goes on where it played",
                    )
                }
                return AudioResult(null, attempt, "inactive")
            }
        }
        val a = ask(id, rt, Hook.AUDIO_SOURCE, AudioQuery.toJson(withIsrc(track), false), AUDIO_MS, AudioStream::parse)
        val refusal = a.value?.let(accept::refusal)
        val asked = listOf(
            PlayAttempt.Ask(
                id,
                if (refusal != null) Outcome.Skipped().key else a.outcome.key,
                a.ms,
                detail = listOfNotNull(picked, refusal ?: detailOf(a.outcome)).joinToString("; "),
            ),
        )
        val found = a.value?.takeIf { refusal == null } ?: run {
            RunnerLog.line("audio: $id had no ${track.title} (${a.ms} ms), it goes on where it played")
            val attempt = attempts.record(track.id, track.title) {
                it.copy(asked = asked, fallback = "the song goes on where it played")
            }
            return AudioResult(null, attempt, if (refusal != null) "not-playable" else "not-found")
        }
        misses.forget(track.id)
        log(id, "audio for ${track.title} (${a.ms} ms, picked in the player)")
        val attempt = attempts.record(track.id, track.title) {
            it.copy(asked = asked, chosen = id, announced = found.qualityLabel(), sourceQuality = qualityLine(id))
        }
        val stream = found.copy(providerId = id)
        val kept = Known(stream, attempt).also { known[track.id] = it }
        return AudioResult(stream, attempt, expiresAt = kept.expiresAt)
    }

    /** Notes what the player did with [trackId]'s latest attempt (or with [attemptId] when given). */
    fun noteAttempt(trackId: String?, attemptId: Long? = null, change: (PlayAttempt) -> PlayAttempt) {
        if (trackId.isNullOrBlank()) return
        runCatching {
            if (attemptId != null) {
                attempts.update(attemptId) { a -> if (a.trackId == trackId) change(a) else a }
            } else {
                attempts.updateLatestAny(trackId, change)
            }
        }
    }

    /**
     * [track] with the ISRC an earlier ask of the same song carried, when it lacks one. The Android
     * app reads it from Spotify's catalogue; the runner has no Spotify account, so it only remembers.
     */
    private fun withIsrc(track: TrackInfo): TrackInfo {
        if (track.id.isBlank()) return track
        if (!track.isrc.isNullOrBlank()) { isrcs[track.id] = track.isrc!!; return track }
        return isrcs[track.id]?.let { track.copy(isrc = it) } ?: track
    }

    /**
     * The first non-null answer in [candidates]' order, but a slow candidate does not hold back one
     * below it that already answered for longer than [graceMs]: once any answer is in, the ones
     * above it still asking get that long, then the highest answer in hand wins (the rest are
     * cancelled). With every candidate above it done, the answer is taken at once.
     */
    internal suspend fun <C, R : Any> firstInOrderWithin(
        candidates: List<C>,
        graceMs: Long = AUDIO_GRACE_MS,
        ask: suspend (C) -> R?,
    ): Pair<C, R>? = coroutineScope {
        val asked = candidates.map { c -> async { answer { ask(c) } } }
        val done = BooleanArray(asked.size)
        val results = arrayOfNulls<Any>(asked.size)
        suspend fun awaitOne() = select<Unit> {
            asked.forEachIndexed { i, d -> if (!done[i]) d.onAwait { done[i] = true; results[i] = it } }
        }
        fun best() = results.indices.firstOrNull { results[it] != null }
        fun settled() = best()?.let { b -> (0 until b).all { done[it] } } == true
        try {
            while (best() == null && done.any { !it }) awaitOne()
            if (best() == null) return@coroutineScope null
            if (!settled()) withTimeoutOrNull(graceMs) { while (!settled()) awaitOne() }
            val b = best()!!
            @Suppress("UNCHECKED_CAST")
            candidates[b] to results[b] as R
        } finally {
            asked.forEach { it.cancel() }
        }
    }

    private suspend fun <R> answer(block: suspend () -> R?): R? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // ── How a source call ended ──

    private class Answer<T>(val value: T?, val outcome: Outcome, val ms: Long)

    private suspend fun <T : Any> ask(id: String, rt: ExtensionRuntime, hook: Hook, input: String, timeoutMs: Long, parse: (String) -> T?): Answer<T> {
        val t0 = System.currentTimeMillis()
        val (value, outcome) = runInterruptible(Dispatchers.IO) { callNow(id, rt, hook, input, timeoutMs, parse) }
        val ms = System.currentTimeMillis() - t0
        if (hook in Outcome.HOOKS) noted(id, hook, outcome, ms)
        return Answer(value, outcome, ms)
    }

    private fun <T : Any> callNow(id: String, rt: ExtensionRuntime, hook: Hook, input: String, timeoutMs: Long, parse: (String) -> T?): Pair<T?, Outcome> {
        busy.merge(id, 1, Int::plus)
        try {
            val raw = rt.call(hook, input, timeoutMs)
            raw?.let { Outcome.parse(hook, it) }?.let { stated -> failures.succeeded(id); return null to stated }
            val out = try { raw?.let(parse) } catch (e: ExtensionException) { log(id, "failed: ${e.message}"); throw e }
            failures.succeeded(id)
            return out to (if (out != null) Outcome.Found else Outcome.NotFound)
        } catch (e: ExtensionBusy) {
            log(id, "${hook.key} skipped: ${e.message}")
            return null to Outcome.of(e)
        } catch (e: ExtensionFault) {
            if (!rt.closed) disable(id, e.message ?: "crashed the sandbox")
            return null to Outcome.Bug(e.message)
        } catch (e: ExtensionException) {
            val o = Outcome.of(e)
            if (!rt.closed) {
                if (o.counts) failed(id, e.message ?: "failed") else log(id, "${hook.key}: ${o.key}, not counted as a failure")
            }
            return null to o
        } catch (e: InterruptedException) {
            throw e
        } catch (t: Throwable) {
            disable(id, t.toString())
            return null to Outcome.Bug(t.toString())
        } finally {
            busy.computeIfPresent(id) { _, n -> (n - 1).takeIf { it > 0 } }
        }
    }

    private fun noted(id: String, hook: Hook, o: Outcome, ms: Long) {
        log(id, "${hook.key}: ${o.describe()} ($ms ms)")
        cooldown.note(id, o)?.let { log(id, "set aside for ${it / 1000} s (${o.key}): not asked meanwhile") }
        when (o) {
            is Outcome.SignIn -> signIns[id] = o.detail.orEmpty()
            Outcome.Found -> signIns.remove(id)
            else -> {}
        }
    }

    // ── Whether each source answers: the `status` hook ──

    private suspend fun probe(id: String, rt: ExtensionRuntime) {
        if ((busy[id] ?: 0) > 0) return
        val mine = scope.async(start = CoroutineStart.LAZY) { probeNow(id, rt) }
        val running = probing.putIfAbsent(id, mine)
        if (running != null) { mine.cancel(); running.join(); return }
        mine.invokeOnCompletion { probing.remove(id, mine) }
        mine.await()
    }

    private suspend fun probeNow(id: String, rt: ExtensionRuntime) {
        val t0 = System.currentTimeMillis()
        val s = runInterruptible(Dispatchers.IO) { ExtensionStatus.probe(rt, STATUS_MS) }
        if (runtimes[id] !== rt) return
        val ms = System.currentTimeMillis() - t0
        val changed = health.record(id, s)
        if (changed && s.live) misses.clear()
        if (changed) refreshProvided()
        if (changed) log(id, when (s.state) {
            "live" -> "status: live${s.detail?.let { " ($it)" } ?: ""} in $ms ms"
            "inactive" -> "status: inactive: ${s.detail ?: "no detail"} in $ms ms"
            else -> "status: no answer (${s.detail ?: "no detail"}) in $ms ms, still used"
        })
    }

    private fun probeAll() = runtimes.forEach { (id, rt) -> scope.launch { probe(id, rt) } }

    /** Re-probes [id]'s `status` immediately, ignoring staleness (used when manual scan or pick retries inactive sources). */
    private suspend fun forceProbe(id: String, rt: ExtensionRuntime) {
        probing[id]?.join()
        if (runtimes[id] !== rt) return
        probe(id, rt)
    }

    private suspend fun probeStale(hook: Hook) {
        val due = registry.extensions.mapNotNull { e ->
            runtimes[e.id]?.takeIf { e.enabled && it.provides(hook) && health.last(e.id) != null && health.stale(e.id, STATUS_EVERY_MS) }?.let { e.id to it }
        }
        if (due.isEmpty()) return
        val (wait, behind) = due.partition { (id, _) -> health.inactive(id) }
        behind.forEach { (id, rt) -> scope.launch { probe(id, rt) } }
        if (wait.isEmpty()) return
        withTimeoutOrNull(STATUS_MS + 500) { coroutineScope { wait.map { (id, rt) -> async { probe(id, rt) } }.forEach { it.await() } } }
    }

    private suspend fun recheckAfterEvent(id: String, rt: ExtensionRuntime) {
        probing[id]?.join()
        if (runtimes[id] !== rt) return
        health.forget(id)
        probe(id, rt)
    }

    // ── Work that waits for the network ──

    /** The marker of an `online` event asked and not yet delivered: it survives a restart. */
    private fun onlineMarker(id: String) = File(dir, "$id/online")

    /** The PC is taken as online (the runner runs beside Spotify): the event goes out at once. */
    private fun askOnline(id: String) {
        runCatching { onlineMarker(id).apply { parentFile?.mkdirs() }.createNewFile() }
        deliverOnline(id)
    }

    private fun deliverOnline(id: String) {
        val rt = runtimes[id] ?: return
        if (!onlineMarker(id).delete()) return
        scope.launch { runCatching { runInterruptible { rt.emit(ExtensionRuntime.EVENT_ONLINE, "{}", ONLINE_MS) } }.onSuccess { recheckAfterEvent(id, rt) }.onFailure { failed(id, it.toString()) } }
    }

    // ── Sandboxes ──

    /** Starts [asked] unless that very package already runs; one start of an extension at a time. */
    internal fun start(asked: InstalledExtension, probe: Boolean = true): Unit = synchronized(startLocks.getOrPut(asked.id) { Any() }) {
        val e = registry.find(asked.id) ?: return
        if (!e.enabled) return
        if (runtimes.containsKey(e.id)) { if (runningSha[e.id] == e.sha256) return else stop(e.id) }
        val p = pkg(e.id) ?: return disable(e.id, "its package is missing")
        if (p.sha256 != e.sha256) return disable(e.id, "its package changed on this PC")
        updates.blocked(e.id, e.sha256)?.let { return disable(e.id, "blocked by Myspoti: ${it.reason.ifBlank { "no reason given" }}") }
        if (Grants.refused(e, p.manifest).isNotEmpty()) return disable(e.id, "it waits for your OK on its page")
        var rt = ExtensionRuntime(p.manifest, p.script, host, e.granted)
        try {
            try {
                rt.start()
            } catch (slow: ExtensionTimeout) {
                rt.close()
                log(e.id, "slow to load: trying once more")
                rt = ExtensionRuntime(p.manifest, p.script, host, e.granted, ExtensionRuntime.Limits(loadMs = SLOW_LOAD_MS))
                rt.start()
            }
            val now = registry.find(e.id)
            if (now == null || !now.enabled || now.sha256 != e.sha256) { rt.close(); return }
            runtimes[e.id] = rt
            runningSha[e.id] = e.sha256
            misses.clear()
            refreshProvided()
            log(e.id, "loaded ${p.manifest.version} (granted: ${e.granted.sorted().joinToString().ifBlank { "nothing" }})")
            if (onlineMarker(e.id).exists()) deliverOnline(e.id)
            if (probe) scope.launch { probe(e.id, rt) }
        } catch (t: Throwable) {
            rt.close()
            disable(e.id, "did not load: ${t.message ?: t}")
        }
    }

    internal fun stop(id: String) {
        runningSha.remove(id)
        runtimes.remove(id)?.close(); cancelAuth(id)
        health.forget(id)
        cooldown.forget(id); signIns.remove(id)
        misses.clear()
        refreshProvided()
    }

    private fun failed(id: String, message: String) {
        errors[id] = message
        if (failures.failed(id)) disable(id, "failed 3 times in a row: $message")
    }

    /** Turns [id] off with [reason], shown on its page. */
    fun disable(id: String, reason: String) {
        stop(id)
        val e = registry.find(id) ?: return
        update { it.put(e.copy(enabled = false, disabledReason = reason)) }
        errors[id] = reason
        log(id, "turned off: $reason")
    }

    /** Changes the registry and writes it whole (temp file and rename), then brings the sources in step. */
    internal fun update(change: (Registry) -> Registry) {
        synchronized(lock) {
            val r = change(registry)
            registry = r
            runCatching { Registry.write(File(dir, "registry.json"), r) }.onFailure { RunnerLog.line("ext: registry not saved: ${it.message}") }
            keepSessionSource(r)
        }
        refreshProvided()
    }

    fun log(id: String, message: String) {
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        logOf(id).add("$stamp $message")
        RunnerLog.line("ext $id: $message")
    }

    private fun logOf(id: String) = logs.getOrPut(id) { ExtensionLog(File(dir, "$id/log.txt")) }
    private fun settingsOf(id: String) = settings.getOrPut(id) { FileStore(File(dir, "$id/settings.json")) }
    private fun storeOf(id: String) = stores.getOrPut(id) { FileStore(File(dir, "$id/storage.json")) }

    // ── Sign-in windows ──

    /** A sign-in page open for an extension: the window process showing it. */
    private class AuthWindow(val id: String, val request: AuthRequest, val process: Process)
    private val authWindows = ConcurrentHashMap<String, AuthWindow>()
    private val authCount = AtomicInteger()

    /**
     * Opens [request] for [extensionId] in a window of its own, as the Android app's ExtensionAuth does: one page per
     * extension at a time (a second is refused while one is open), cookies in the extension's folder (`<id>/webview`,
     * never the app's or another extension's, gone with the extension), and back only the address that reached the
     * callback, as the `auth` event. The window ([authCommand]) gets the request as one JSON line on stdin, keeps stdin
     * open as the sign of the runner being alive, and answers one JSON line on stdout (`{url}` or `{error}`). Its id at once.
     */
    private fun openAuth(extensionId: String, request: AuthRequest): String {
        val command = authCommand ?: throw UnsupportedOperationException("the sign-in window is not installed on this PC")
        val profile = File(dir, "$extensionId/webview")
        val w = synchronized(authWindows) {
            check(!authWindows.containsKey(extensionId)) { "a sign-in page is already open" }
            profile.mkdirs()
            val process = try {
                ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (e: IOException) {
                throw IllegalStateException("the sign-in window could not start: ${e.message}")
            }
            AuthWindow("auth-${authCount.incrementAndGet()}", request, process).also { authWindows[extensionId] = it }
        }
        val line = buildJsonObject {
            put("url", JsonPrimitive(request.url))
            put("callback", JsonPrimitive(request.callback))
            put("hidden", JsonPrimitive(request.hidden))
            put("profile", JsonPrimitive(profile.absolutePath))
            put("name", JsonPrimitive(registry.find(extensionId)?.name ?: extensionId))
            put("hiddenMs", JsonPrimitive(AuthRequest.HIDDEN_MS))
            put("timeoutMs", JsonPrimitive(AuthRequest.TIMEOUT_MS))
        }.toString()
        // A window that ended at once is told by its missing answer below.
        runCatching { w.process.outputStream.apply { write((line + "\n").toByteArray(Charsets.UTF_8)); flush() } }
        log(extensionId, "sign-in ${w.id} opened on ${java.net.URI(request.url).host}" + if (request.hidden) " (hidden)" else "")
        scope.launch { awaitAuth(extensionId, w) }
        return w.id
    }

    /** Waits for [w]'s answer and delivers it, unless the page was cancelled meanwhile. */
    private suspend fun awaitAuth(extensionId: String, w: AuthWindow) {
        val late = AtomicBoolean()
        val watchdog = scope.launch { delay(authHelperMs); late.set(true); end(w.process) }
        val line = runInterruptible { runCatching { w.process.inputStream.bufferedReader(Charsets.UTF_8).readLine() }.getOrNull() }
        watchdog.cancel()
        val answer = line?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val url = answer?.get("url")?.jsonPrimitive?.contentOrNull
        val error = answer?.get("error")?.jsonPrimitive?.contentOrNull
        val result = when {
            // The window's check is the engine's: an address that does not reach the callback is never handed over.
            url != null && w.request.reached(url) -> AuthResult(w.id, url = url)
            error != null -> AuthResult(w.id, error = error.take(200))
            late.get() -> AuthResult(w.id, error = "timeout")
            else -> AuthResult(w.id, error = "helper-failed")
        }
        runCatching { w.process.outputStream.close() }
        if (!runInterruptible { w.process.waitFor(5, TimeUnit.SECONDS) }) end(w.process)
        if (authWindows.remove(extensionId, w)) authDone(extensionId, result)
    }

    /** The extension stopped: its page goes, without an answer. */
    private fun cancelAuth(extensionId: String) {
        authWindows.remove(extensionId)?.let { end(it.process) }
    }

    /** Ends a window process and what it started (the web view's browser processes). */
    private fun end(process: Process) {
        runCatching { process.descendants().forEach { it.destroyForcibly() } }
        process.destroyForcibly()
    }

    /** Delivers a sign-in page's outcome to [id], as the Android app's `Extensions.authDone`; the address itself is never logged. */
    private fun authDone(id: String, result: AuthResult) {
        val rt = runtimes[id] ?: return
        log(id, "sign-in ${result.id}: ${if (result.url != null) "reached the callback" else result.error}")
        if (result.url != null) signIns.remove(id)
        val json = Json.encodeToString(AuthResult.serializer(), result)
        scope.launch { runCatching { runInterruptible { rt.emit(ExtensionRuntime.EVENT_AUTH, json, AUTH_MS) } }.onSuccess { recheckAfterEvent(id, rt) }.onFailure { failed(id, it.toString()) } }
    }

    // ── What the sandbox reaches of the PC ──

    /**
     * The PC's [Host]. Every call arrives checked by the sandbox (actions granted, hosts listed,
     * request limits). The runner has no screen of its own (only the sign-in window it starts), no
     * Spotify account and no player: what needs one answers as a host without it does (a refusal, an
     * error or nothing), so an extension meets on the PC exactly the limits it would meet on a phone
     * without that feature.
     */
    private val host = object : Host {
        override fun http(extensionId: String, request: HttpRequest): HttpResponse = send(request, userAgent(extensionId))

        override fun log(extensionId: String, message: String) = this@Runner.log(extensionId, message)

        override fun storage(extensionId: String): Storage = storeOf(extensionId)

        override fun setting(extensionId: String, key: String): String? = settingsOf(extensionId).get(key)

        /** Headless: the message goes to the extension's log. */
        override fun notify(extensionId: String, text: String) = this@Runner.log(extensionId, "notify: $text")

        /** No screen to ask on: a destructive change is refused, as a host without a screen answers. */
        override suspend fun confirm(extensionId: String, text: String): Boolean {
            this@Runner.log(extensionId, "refused (no screen to ask on): ${text.lineSequence().first()}")
            return false
        }

        override fun rawGrants(extensionId: String) = registry.find(extensionId)?.rawGrants.orEmpty()

        /** A sign-in page in a window of its own (WebView2), when the PC has one ([authCommand]). */
        override fun openAuth(extensionId: String, request: AuthRequest): String = this@Runner.openAuth(extensionId, request)

        override fun whenOnline(extensionId: String) = askOnline(extensionId)
    }
}

/**
 * What the PC can play, from a request's `accept`: `{ codecs: ["flac", "opus", "mp3", "vorbis"], manifest: false, transform: false, manifestCodecs?: [...] }`
 * (a DASH manifest only with `manifest: true` and codec in `manifestCodecs ?: codecs`; an encrypted `transform` stream only with `transform: true`).
 */
class Accept(
    val codecs: Set<String>,
    val manifest: Boolean,
    val transform: Boolean = false,
    val manifestCodecs: Set<String>? = null,
) {
    /** Why [a] cannot be played here, for the attempt's detail; null: it can (or its format is not said). */
    fun refusal(a: AudioStream): String? {
        if (a.transform != null && !transform) return "not playable here: its audio is encrypted (transform), which the PC does not decrypt"
        if (a.manifest != null && a.transform != null) return "not playable here: encrypted DASH (transform + manifest) is not supported"
        if (a.manifest != null && !manifest) return "not playable here: a DASH manifest, which the PC does not play"
        val format = formatOf(a)
        if (a.manifest != null) {
            val allowedManifestCodecs = manifestCodecs ?: codecs
            if (allowedManifestCodecs.isEmpty()) {
                return if (format != null) {
                    "not playable here: DASH $format is not one of (none)"
                } else {
                    "not playable here: no DASH codecs are accepted"
                }
            }
            if (format != null && format !in allowedManifestCodecs) {
                return "not playable here: DASH $format is not one of ${allowedManifestCodecs.sorted().joinToString()}"
            }
            return null
        }
        return format?.takeIf { it !in codecs }?.let { "not playable here: $it is not one of ${codecs.sorted().joinToString()}" }
    }

    companion object {
        val DEFAULT = Accept(setOf("flac", "opus", "mp3", "vorbis"), manifest = false, transform = false)

        /** The format [a] is in, from the codec it announced, else its MIME type, else its manifest, else its address; null when nothing says. */
        fun formatOf(a: AudioStream): String? =
            a.codec?.let(::codec)
                ?: a.mimeType?.let(::mime)
                ?: a.manifest?.let(::manifestCodec)
                ?: if (a.url.isNotEmpty()) extension(a.url) else null

        private fun manifestCodec(manifest: String): String? {
            val mpd = runCatching { String(Base64.getMimeDecoder().decode(manifest), Charsets.UTF_8) }.getOrNull() ?: return null
            val found = Regex("""\bcodecs\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(mpd)
                .map { codec(it.groupValues[1].substringBefore(',')) }
                .toSet()
            return found.singleOrNull()
        }

        private fun codec(c: String): String = c.trim().lowercase().let { v ->
            when {
                v == "mp3" || v == "mpeg" || v == "mpga" || v == "mp3float" -> "mp3"
                v.startsWith("mp4a") || v == "aac" || v == "he-aac" || v == "aac-lc" -> "aac"
                v == "ogg" || v == "vorbis" -> "vorbis"
                v == "fla" || v == "flac" -> "flac"
                else -> v
            }
        }

        private fun mime(type: String): String? {
            val t = type.lowercase()
            Regex("codecs\\s*=\\s*\"?([^\";,]+)").find(t)?.let { return codec(it.groupValues[1]) }
            return when (t.substringBefore(';').trim()) {
                "audio/flac", "audio/x-flac" -> "flac"
                "audio/mpeg", "audio/mp3", "audio/mpeg3" -> "mp3"
                "audio/opus" -> "opus"
                "audio/ogg", "audio/vorbis", "application/ogg" -> "vorbis"
                "audio/aac", "audio/aacp", "audio/x-aac", "audio/x-m4a", "audio/m4a" -> "aac"
                // audio/mp4 holds AAC or FLAC: not told by the type alone.
                else -> null
            }
        }

        private fun extension(url: String): String? =
            when (url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
                "flac" -> "flac"
                "mp3" -> "mp3"
                "opus" -> "opus"
                "ogg", "oga" -> "vorbis"
                "m4a", "aac", "m4b" -> "aac"
                else -> null
            }
    }
}
