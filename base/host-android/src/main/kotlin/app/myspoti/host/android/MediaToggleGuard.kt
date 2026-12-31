// @file MediaToggleGuard.kt
// @brief Guards KEYCODE_MEDIA_PLAY_PAUSE toggles against rapid duplicate and post-pause races.
package app.myspoti.host.android

/**
 * Guards [android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE] toggles against dual-link headset races:
 * when a headset is active over both phone Bluetooth (LE Audio / AVRCP) and a USB audio dongle
 * (HID), wear detection or a single button press delivers both an explicit pause/play and a
 * `PLAY_PAUSE` toggle (or two toggles) tens to hundreds of milliseconds apart.
 *
 * Explicit play/pause commands always execute; only a `PLAY_PAUSE` toggle arriving within
 * [guardWindowMs] (default 600 ms) of a recent playback state transition is suppressed.
 * Intentional second `PLAY_PAUSE` toggles within 600 ms (including double-tap-to-skip on headsets
 * that emit two `PLAY_PAUSE` events) are therefore suppressed by design to eliminate dual-link
 * Bluetooth/USB-dongle pause-then-resume bounces.
 */
class MediaToggleGuard(
    private val guardWindowMs: Long = DEFAULT_GUARD_WINDOW_MS,
) {
    enum class Action { PLAY, PAUSE, IGNORE }

    private var lastTransitionAtMs: Long? = null

    /** Records an explicit pause/stop; arms the guard only when it paused active playback. */
    @Synchronized
    fun recordPause(wasPlaying: Boolean, nowMs: Long) {
        if (wasPlaying) lastTransitionAtMs = nowMs
    }

    /** Records an explicit play; arms the guard only when it started paused playback. */
    @Synchronized
    fun recordPlay(wasPlaying: Boolean, nowMs: Long) {
        if (!wasPlaying) lastTransitionAtMs = nowMs
    }

    /**
     * Resolves a `KEYCODE_MEDIA_PLAY_PAUSE` toggle.
     * Returns [Action.IGNORE] when a state transition occurred within [guardWindowMs] without
     * extending the guard window; otherwise records [nowMs] and returns [Action.PAUSE] when
     * [isPlaying] or [Action.PLAY] when paused.
     */
    @Synchronized
    fun onPlayPause(isPlaying: Boolean, nowMs: Long): Action {
        val last = lastTransitionAtMs
        if (last != null && nowMs >= last && nowMs - last < guardWindowMs) {
            return Action.IGNORE
        }
        lastTransitionAtMs = nowMs
        return if (isPlaying) Action.PAUSE else Action.PLAY
    }

    /** Elapsed ms since the last guarded transition, or null when none is recorded. */
    @Synchronized
    fun elapsedSinceLastTransitionMs(nowMs: Long): Long? =
        lastTransitionAtMs?.let { (nowMs - it).coerceAtLeast(0L) }

    @Synchronized
    fun reset() {
        lastTransitionAtMs = null
    }

    companion object {
        /** Covers Android's ~300 ms MediaSession double-tap wait plus dual-link BT/USB jitter. */
        const val DEFAULT_GUARD_WINDOW_MS = 600L
    }
}
