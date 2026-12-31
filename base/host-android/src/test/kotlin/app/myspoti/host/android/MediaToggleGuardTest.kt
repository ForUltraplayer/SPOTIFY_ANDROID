// @file MediaToggleGuardTest.kt
// @brief Unit tests for MediaToggleGuard duplicate and post-pause toggle suppression.
package app.myspoti.host.android

import app.myspoti.host.android.MediaToggleGuard.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaToggleGuardTest {
    @Test fun singlePlayPauseTogglesNormally() {
        val guard = MediaToggleGuard()
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 0L))
        assertEquals(Action.PLAY, guard.onPlayPause(isPlaying = false, nowMs = 600L))
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 1_500L))
    }

    @Test fun playPauseWithinGuardWindowAfterExternalPauseIsIgnored() {
        val guard = MediaToggleGuard()
        guard.recordPause(wasPlaying = true, nowMs = 53L)
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = false, nowMs = 307L))
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = false, nowMs = 652L))
        // Ignored toggles must not extend the guard window beyond 600 ms after the pause at 53 ms.
        assertEquals(Action.PLAY, guard.onPlayPause(isPlaying = false, nowMs = 653L))
    }

    @Test fun redundantPauseWhileAlreadyPausedDoesNotArmGuard() {
        val guard = MediaToggleGuard()
        guard.recordPause(wasPlaying = false, nowMs = 100L)
        assertEquals(Action.PLAY, guard.onPlayPause(isPlaying = false, nowMs = 200L))
    }

    @Test fun doublePlayPauseWithin18To300MsTogglesOnlyOnce() {
        val guard = MediaToggleGuard()
        // Playing -> paused, rapid duplicate toggles suppressed, deliberate toggle after 600 ms allowed.
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 1_000L))
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = false, nowMs = 1_018L))
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = false, nowMs = 1_300L))
        // Paused -> playing, rapid duplicate toggles suppressed, deliberate toggle after 600 ms allowed.
        assertEquals(Action.PLAY, guard.onPlayPause(isPlaying = false, nowMs = 1_600L))
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = true, nowMs = 1_618L))
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = true, nowMs = 1_900L))
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 2_200L))
    }

    @Test fun playPauseWithinGuardWindowAfterExternalPlayIsIgnored() {
        val guard = MediaToggleGuard()
        guard.recordPlay(wasPlaying = false, nowMs = 1_000L)
        assertEquals(Action.IGNORE, guard.onPlayPause(isPlaying = true, nowMs = 1_053L))
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 1_600L))
    }

    @Test fun redundantPlayWhileAlreadyPlayingDoesNotArmGuard() {
        val guard = MediaToggleGuard()
        guard.recordPlay(wasPlaying = true, nowMs = 1_000L)
        assertEquals(Action.PAUSE, guard.onPlayPause(isPlaying = true, nowMs = 1_050L))
    }

    @Test fun resetClearsGuard() {
        val guard = MediaToggleGuard()
        guard.recordPause(wasPlaying = true, nowMs = 1_000L)
        guard.reset()
        assertEquals(Action.PLAY, guard.onPlayPause(isPlaying = false, nowMs = 1_050L))
    }
}
