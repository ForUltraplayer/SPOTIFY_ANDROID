// @file MixedShuffleTest.kt
// @brief Shuffle of a mixed list, with the real local player and a stand-in for Spotify's page.
package com.music.spotui.di

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import app.myspoti.host.android.MyspotiRuntime
import app.myspoti.spotify.SpotifyApi
import app.myspoti.spotify.bridge.BridgeHost
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalFileMatch
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.data.local.MixedRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MixedShuffleTest {
    /** Spotify's page: answers every call, keeps the plays it was asked for and says the song plays. */
    private class FakePage : BridgeHost {
        override val messages = MutableSharedFlow<String>(extraBufferCapacity = 64)
        val plays = CopyOnWriteArrayList<String>()
        override suspend fun evaluate(script: String) {
            val m = Regex("""Myspoti\.call\((\d+), "([^"]+)", (.*)\)\.catch""", RegexOption.DOT_MATCHES_ALL).find(script) ?: return
            messages.emit("""{"type":"result","id":${m.groupValues[1]},"ok":true,"value":null}""")
            if (m.groupValues[2] != "player.play") return
            plays += m.groupValues[3]
            val track = Regex(""""trackUri":"([^"]+)"""").find(m.groupValues[3])!!.groupValues[1]
            messages.emit("""{"type":"state","state":{"track":{"kind":"track","uri":"$track","uid":"u","name":"$track","durationMs":200000},"contextUri":"spotify:playlist:mixed",
                |"isPaused":false,"isBuffering":false,"repeat":0,"positionMs":0,"timestamp":${System.currentTimeMillis()},"restrictions":{}}}""".trimMargin())
        }
    }

    @get:Rule val folder = TemporaryFolder()
    private val list = "spotify:playlist:mixed"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val page = FakePage()
    private val shown get() = Graph.currentSongState.shuffle

    /** A minute of silence named [id]: the player skips a file that is not there. */
    private fun silence(id: Int) = File(folder.root, "$id").apply {
        if (!exists()) writeBytes(ByteBuffer.allocate(44 + 480_000).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + 480_000).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(8_000).putShort(1).putShort(8).put("data".toByteArray()).putInt(480_000).put(ByteArray(480_000) { -128 }).array())
    }
    private fun file(id: Int) = MixedRow.Spotify(SongsModel(id = id, title = "File $id", album = "", singer = "", coverUri = "",
        url = "local:${silence(id).toURI()}", spotifyTrackId = "", rowUid = "r$id", durationMs = 45_000), "sp:r$id")
    private fun streamed(id: Int) = MixedRow.Spotify(SongsModel(id = id, title = "Song $id", album = "", singer = "", coverUri = "",
        url = "spotify:track:s$id", spotifyTrackId = "s$id", rowUid = "r$id", durationMs = 45_000), "sp:r$id")
    private fun track(id: Int): LocalTrack = LocalFileMatch.track(file(id).song)
    private val files by lazy { (1..6).map(::file) }

    private fun play(rows: List<MixedRow>, at: Int, shuffle: Boolean = false) { MixedPlayback.play(list, "Mixed", rows, at, shuffle); idle() }
    /** The commands to the page go one after another, with short fades: 3 s of the phone's clock. */
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
    private fun setShuffle(on: Boolean) { SongPlayer.setShuffle(on); idle() }
    private fun current() = LocalPlayer.current()?.id?.toInt()
    private fun upcoming() = LocalPlayer.upcoming().map { it.second.id.toInt() }
    /** Everything the local player holds, in play order. */
    @Suppress("UNCHECKED_CAST")
    private fun order() = (LocalPlayer::class.java.getDeclaredField("tracks").apply { isAccessible = true }.get(LocalPlayer) as List<LocalTrack>).map { it.id.toInt() }
    /** What Spotify's page last reported, as the player shows it. */
    @Suppress("UNCHECKED_CAST")
    private fun showing(id: Int) {
        val state = SongPlayer::class.java.getDeclaredField("_nowPlaying").apply { isAccessible = true }.get(SongPlayer) as androidx.compose.runtime.MutableState<SongPlayer.NowPlaying>
        state.value = SongPlayer.NowPlaying(uri = "spotify:track:s$id", contextUri = list)
    }

    @Before fun setUp() {
        Graph::class.java.getDeclaredField("app").apply { isAccessible = true }.set(Graph, RuntimeEnvironment.getApplication())
        // Connected: the songs Spotify plays stay in the list.
        val network = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        shadowOf(network).setNetworkCapabilities(network.activeNetwork, ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })
        val api = SpotifyApi(page, scope)
        MyspotiRuntime::class.java.getDeclaredField("spotify").apply { isAccessible = true }.set(MyspotiRuntime, api)
        idle()
        page.messages.tryEmit("""{"type":"ready"}""")
        idle()
        SongPlayer.setRepeatMode(LocalRepeat.OFF)
        shown.value = false
    }

    @After fun tearDown() {
        LocalPlayer.stop(); MixedPlayback.end(); idle()
        scope.cancel()
    }

    @Test fun shuffleOffAfterNextOnTheLastSongPutsTheListBack() {
        play(files, 0)
        setShuffle(true)
        repeat(5) { LocalPlayer.next() }
        assertEquals(emptyList<Int>(), upcoming())
        val last = current()
        LocalPlayer.next()
        assertEquals("nothing comes after it: the last song plays on", last, current())
        setShuffle(false)
        assertEquals((1..6).toList(), order())
        assertEquals(last, current())
    }

    @Test fun theListStartsOverWithRepeat() {
        play(files, 5)
        SongPlayer.setRepeatMode(LocalRepeat.ALL)
        assertTrue(MixedPlayback.runEnded())
        assertEquals(1, current())
    }

    @Test fun theShuffleButtonFollowsAPlayOfTheList() {
        play(files, 0)
        SongPlayer.setShuffle(true); shown.value = true
        play(files, 0)
        assertEquals((1..6).toList(), order())
        assertFalse("a row tapped plays the list in its order", shown.value)
        play(files, 2, shuffle = true)
        assertTrue(shown.value)
    }

    @Test fun shuffleKeepsAPausedFilePaused() {
        play(files, 1)
        LocalPlayer.pause()
        listOf(true, false).forEach { on ->
            setShuffle(on)
            assertFalse("shuffle $on", LocalPlayer.playWhenReady())
            assertEquals(2, current())
        }
        assertEquals((1..6).toList(), order())
        play(files, 3)
        assertTrue("a row tapped while paused plays", LocalPlayer.playWhenReady())
    }

    @Test fun shuffleKeepsAPlayingFilePlaying() {
        play(files, 1)
        setShuffle(true)
        assertTrue(LocalPlayer.playWhenReady())
        assertEquals(2, current())
        assertEquals("the song playing first, then each other once", setOf(1, 3, 4, 5, 6), upcoming().toSet())
        assertEquals(5, upcoming().size)
    }

    @Test fun shuffleKeepsAQueuedSongPlaying() {
        play(files, 1)
        LocalPlayer.enqueue(track(99), next = true)
        LocalPlayer.next()
        assertEquals(99, current())
        setShuffle(true)
        assertEquals(99, current())
        assertEquals(setOf(1, 3, 4, 5, 6), upcoming().toSet())
        setShuffle(false)
        assertEquals(99, current())
        assertEquals("the list goes on after the row before it", listOf(3, 4, 5, 6), upcoming())
    }

    @Test fun shuffleKeepsTheSongsQueued() {
        play(files, 1)
        LocalPlayer.enqueue(track(99), next = true)
        setShuffle(true)
        assertEquals(99, upcoming().first())
        assertEquals(1, LocalPlayer.queuedCount())
        setShuffle(false)
        assertEquals(listOf(99, 3, 4, 5, 6), upcoming())
    }

    @Test fun aRunAmongSpotifySongsIsShuffledUnderTheSongPlaying() {
        // Two files, then a song Spotify plays: the run is as long as the files that follow each other.
        play(listOf(file(1), file(2), streamed(3), file(4)), 0)
        assertEquals(listOf(1, 2), order())
        repeat(6) {
            setShuffle(true)
            assertEquals(1, current())
            assertTrue("only files that follow in the order: ${order()}", order().toSet() in setOf(setOf(1), setOf(1, 2), setOf(1, 4), setOf(1, 2, 4)))
            setShuffle(false)
            assertEquals(listOf(1, 2), order())
        }
        LocalPlayer.next(); LocalPlayer.next(); idle()
        assertEquals("Spotify goes on after the run", 1, page.plays.count { "spotify:track:s3" in it })
    }

    @Test fun shuffleOfASpotifySongPausedWaitsForPlay() {
        play(listOf(streamed(1), streamed(2), streamed(3), file(4)), 1)
        showing(2)
        val before = page.plays.size
        assertTrue(before > 0)
        SongPlayer.pause(); idle()
        setShuffle(true)
        assertEquals("nothing is played while paused", before, page.plays.size)
        assertEquals(true, MixedPlayback.shuffleShown(list))
        SongPlayer.play(); idle()
        assertEquals("the new order goes out with the play", before + 1, page.plays.size)
        assertTrue(page.plays.last(), """"trackUri":"spotify:track:s2"""" in page.plays.last() && """"order":["spotify:track:s2"""" in page.plays.last())
    }

    @Test fun shuffleOfASpotifySongPlayingGoesOutAtOnce() {
        play(listOf(streamed(1), streamed(2), streamed(3), file(4)), 1)
        showing(2)
        val before = page.plays.size
        setShuffle(true)
        assertEquals(before + 1, page.plays.size)
    }

    @Test fun aSkipWhileTheOrderWaitsPlaysItFromTheNewSong() {
        play(listOf(streamed(1), streamed(2), streamed(3)), 0)
        showing(1)
        SongPlayer.pause(); idle()
        setShuffle(true)
        val before = page.plays.size
        assertTrue("Spotify's next went by the old order", MixedPlayback.engineMoved(list, "s2")); idle()
        assertEquals(before + 1, page.plays.size)
        assertTrue(page.plays.last(), """"trackUri":"spotify:track:s2"""" in page.plays.last())
        assertFalse("the order went out once", MixedPlayback.resume())
    }

    @Test fun theListPlayedBySpotifyItselfIsNoLongerThisOne() {
        play(files, 5)
        LocalPlayer.stop()
        assertFalse(MixedPlayback.engineMoved(list, "s1"))
        assertNull("a smart shuffle of the same playlist steers itself", MixedPlayback.uri)
    }

    @Test fun aListThatIsNotMixedKeepsItsOwnShuffle() {
        LocalPlayer.play((1..6).map(::track), 1, contextUri = "spotify:playlist:plain"); idle()
        assertNull(MixedPlayback.uri)
        assertFalse(MixedPlayback.setShuffle(true))
        LocalPlayer.enqueue(track(99), next = true)
        LocalPlayer.pause()
        setShuffle(true)
        assertTrue(LocalPlayer.shuffled)
        assertFalse(LocalPlayer.playWhenReady())
        assertEquals(2, current())
        assertEquals(99, upcoming().first())
        setShuffle(false)
        assertEquals(listOf(1, 2, 99, 3, 4, 5, 6), order())
        repeat(6) { LocalPlayer.next() }
        assertEquals(6, current())
        assertFalse(MixedPlayback.runEnded())
        SongPlayer.setRepeatMode(LocalRepeat.ALL)
        LocalPlayer.next()
        assertEquals("the list starts over", 1, current())
        assertFalse("a list that is not mixed leaves the button alone", shown.value)
    }
}
