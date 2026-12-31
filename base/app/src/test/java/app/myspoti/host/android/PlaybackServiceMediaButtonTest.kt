// @file PlaybackServiceMediaButtonTest.kt
// @brief Robolectric tests verifying PlaybackService media button handling and toggle race guard.
package app.myspoti.host.android

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaybackServiceMediaButtonTest {
    private lateinit var app: Application
    private lateinit var serviceController: ServiceController<PlaybackService>
    private lateinit var service: PlaybackService
    private var nowMs = 1_000L
    private var playCalls = 0
    private var pauseCalls = 0
    private var nextCalls = 0
    private var previousCalls = 0
    private val skipDeltas = mutableListOf<Long>()
    private var playing = true

    private fun info(isPlaying: Boolean) = NowPlayingInfo(
        id = "spotify:track:test",
        title = "Test Track",
        artist = "Test Artist",
        album = "Test Album",
        coverUrl = null,
        durationMs = 180_000L,
        positionMs = 10_000L,
        playing = isPlaying,
    )

    private fun mediaButtonIntent(
        keyCode: Int,
        action: Int = KeyEvent.ACTION_DOWN,
        repeatCount: Int = 0,
    ): Intent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
        Intent.EXTRA_KEY_EVENT,
        KeyEvent(0L, 0L, action, keyCode, repeatCount),
    )

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        nowMs = 1_000L
        playCalls = 0
        pauseCalls = 0
        nextCalls = 0
        previousCalls = 0
        skipDeltas.clear()
        playing = true

        PlaybackService.clock = { nowMs }
        PlaybackService.toggleGuard.reset()
        serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        service = serviceController.get()
        PlaybackService.controls = object : PlaybackControls {
            override fun play() {
                playCalls++
                playing = true
                PlaybackService.update(app, info(isPlaying = true))
            }

            override fun pause() {
                pauseCalls++
                playing = false
                PlaybackService.update(app, info(isPlaying = false))
            }

            override fun next() { nextCalls++ }
            override fun previous() { previousCalls++ }
            override fun seekTo(ms: Long) {}
            override fun setLiked(liked: Boolean) {}
            override fun playFromMediaId(mediaId: String) {}
            override fun playFromSearch(query: String) {}
            override fun setRemoteVolume(volume: Int) {}
            override fun skipBy(deltaMs: Long) { skipDeltas.add(deltaMs) }
        }
        PlaybackService.update(app, info(isPlaying = true))
    }

    @After fun tearDown() {
        PlaybackService.controls = null
        PlaybackService.clock = SystemClock::elapsedRealtime
        PlaybackService.end()
        serviceController.destroy()
        PlaybackService.toggleGuard.reset()
    }

    @Test fun normalSinglePlayPauseTogglesImmediately() {
        val cb = service.mediaSessionCallback
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertEquals(0, playCalls)
        assertFalse(playing)

        // Matching ACTION_UP is consumed with no extra call.
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP)))
        assertEquals(1, pauseCalls)
        assertEquals(0, playCalls)

        // After the guard window, a single toggle resumes playback immediately.
        nowMs += 700L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, playCalls)
        assertEquals(1, pauseCalls)
        assertTrue(playing)
    }

    @Test fun delayedPlayPauseAfterOnPauseDoesNotResume() {
        val cb = service.mediaSessionCallback
        nowMs = 1_053L
        cb.onPause()
        assertEquals(1, pauseCalls)
        assertFalse(playing)

        // Delayed USB HID PLAY_PAUSE toggle arriving 254 ms after explicit Bluetooth pause is suppressed.
        nowMs = 1_307L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(0, playCalls)
        assertFalse(playing)

        // A deliberate user tap after the 600 ms window resumes playback normally.
        nowMs = 1_700L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, playCalls)
        assertTrue(playing)
    }

    @Test fun usbPlayPauseFirstThenBtOnPauseStaysPaused() {
        val cb = service.mediaSessionCallback
        nowMs = 1_000L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertFalse(playing)

        nowMs = 1_053L
        cb.onPause()
        assertEquals(2, pauseCalls)
        assertFalse(playing)

        nowMs = 1_307L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(0, playCalls)
        assertFalse(playing)
    }

    @Test fun explicitMediaPlayStillPlaysImmediatelyAfterOnPause() {
        val cb = service.mediaSessionCallback
        nowMs = 1_000L
        cb.onPause()
        assertEquals(1, pauseCalls)
        assertFalse(playing)

        // Explicit KEYCODE_MEDIA_PLAY bypasses the toggle guard even 50 ms after onPause().
        nowMs = 1_050L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertEquals(1, playCalls)
        assertTrue(playing)

        // Explicit KEYCODE_MEDIA_PAUSE pauses and arms the guard against a trailing toggle.
        nowMs = 1_100L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertEquals(2, pauseCalls)
        assertFalse(playing)

        nowMs = 1_200L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, playCalls)
        assertFalse(playing)
    }

    @Test fun doublePlayPauseWithin18To300MsTogglesOnlyOnce() {
        val cb = service.mediaSessionCallback
        nowMs = 2_000L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertEquals(0, playCalls)

        nowMs = 2_018L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        nowMs = 2_300L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertEquals(0, playCalls)

        nowMs = 3_000L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, playCalls)
        assertEquals(1, pauseCalls)

        nowMs = 3_050L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, playCalls)
        assertEquals(1, pauseCalls)
    }

    @Test fun actionUpAndKeyRepeatsDoNotToggle() {
        val cb = service.mediaSessionCallback
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, repeatCount = 1)))
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP, repeatCount = 0)))
        assertEquals(0, playCalls)
        assertEquals(0, pauseCalls)
        assertTrue(playing)
    }

    @Test fun nextPreviousAndHeadsetSkipKeysPreserved() {
        val cb = service.mediaSessionCallback
        cb.onSkipToNext()
        cb.onSkipToPrevious()
        assertEquals(1, nextCalls)
        assertEquals(1, previousCalls)

        // NEXT/PREVIOUS continue to fall through to framework callback unchanged.
        assertFalse(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_NEXT)))
        assertFalse(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PREVIOUS)))

        // Fast-forward continues to be handled by HeadsetButtons.
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)))
    }

    @Test fun foregroundToggleSurvivesServiceCreateAndSuppressesDelayedDuplicate() {
        serviceController.destroy()
        PlaybackService.end()
        assertFalse(PlaybackService.isRunning)

        // Restored paused track exists before PlaybackService is started.
        playing = false
        PlaybackService.update(app, info(isPlaying = false))
        assertFalse(PlaybackService.isRunning)

        // Foreground MainActivity PLAY_PAUSE resumes playback and arms the shared guard.
        nowMs = 5_000L
        assertEquals(MediaToggleGuard.Action.PLAY, PlaybackService.toggleGuard.onPlayPause(isPlaying = false, nowMs = nowMs))
        playing = true
        PlaybackService.update(app, info(isPlaying = true))

        // Service creation (from startForegroundService) must not erase the guard timestamp.
        serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        service = serviceController.get()
        assertTrue(PlaybackService.isRunning)

        // Delayed duplicate toggle arriving 300 ms later is still suppressed.
        nowMs = 5_300L
        assertTrue(service.mediaSessionCallback.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(0, pauseCalls)
        assertEquals(0, playCalls)
        assertTrue(playing)

        // Deliberate toggle at 600 ms executes normally.
        nowMs = 5_600L
        assertTrue(service.mediaSessionCallback.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertFalse(playing)

        // Explicit teardown on sign-out still resets the guard.
        PlaybackService.end()
        assertNull(PlaybackService.toggleGuard.elapsedSinceLastTransitionMs(nowMs))
    }

    @Test fun droppedCommandsWithoutControlsDoNotArmToggleGuard() {
        val cb = service.mediaSessionCallback
        val savedControls = PlaybackService.controls
        PlaybackService.controls = null
        PlaybackService.toggleGuard.reset()

        nowMs = 2_000L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        nowMs = 2_050L
        cb.onPause()
        nowMs = 2_060L
        cb.onStop()
        PlaybackService.update(app, info(isPlaying = false))
        nowMs = 2_070L
        cb.onPlay()
        assertEquals(0, playCalls)
        assertEquals(0, pauseCalls)
        assertNull(PlaybackService.toggleGuard.elapsedSinceLastTransitionMs(2_070L))

        // Re-attach controls: a toggle 100 ms later must not be suppressed by dropped commands.
        PlaybackService.controls = savedControls
        playing = true
        PlaybackService.update(app, info(isPlaying = true))
        nowMs = 2_170L
        assertTrue(cb.onMediaButtonEvent(mediaButtonIntent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertEquals(1, pauseCalls)
        assertFalse(playing)
    }
}
