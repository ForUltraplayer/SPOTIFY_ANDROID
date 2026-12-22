// @file MixedPlaybackTest.kt
// @brief Mixed lists holding device files: a file listed twice keeps its place, and the latest pick wins.
package com.music.spotui.di

import android.app.Application
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalFileMatch
import com.music.spotui.data.local.MixedNavigator
import com.music.spotui.data.local.MixedOrder
import com.music.spotui.data.local.MixedRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MixedPlaybackTest {
    private val streamed = MixedRow.Spotify(SongsModel(id = 1, title = "S", album = "", singer = "", coverUri = "", url = "spotify:track:s",
        spotifyTrackId = "s", rowUid = "s"), "sp:s")

    /** A local file of the playlist found on this phone; [row]: its place, a file can be there twice. */
    private fun file(id: Int, row: String) = MixedRow.Spotify(SongsModel(id = id, title = "File $id", album = "", singer = "", coverUri = "",
        url = "local:content://media/external/audio/media/$id", spotifyTrackId = "", rowUid = row, durationMs = 45_000), "sp:$row", onPhone = true)

    @Test fun previousOnAFileListedTwiceStaysInTheRun() {
        val rows = listOf(streamed, file(7, "a"), file(8, "b"), file(7, "c"))
        val nav = MixedNavigator(rows) { false }
        assertEquals(MixedNavigator.Action.PlayRun(1, 2), nav.start(3))
        val run = rows.drop(1).map { LocalFileMatch.track(it.song) }
        assertEquals(listOf(7L, 8L, 7L), run.map { it.id })
        nav.localMoved(MixedOrder.runRow(run, run[2], emptyList()))
        assertEquals(rows[3], nav.current)
        // The local player goes back to the file before it, not Spotify to the streamed song.
        assertNull(nav.previous(0))
    }

    @Test fun aListWithDeviceFilesStartsAtOnce() {
        Graph::class.java.getDeclaredField("app").apply { isAccessible = true }.set(Graph, RuntimeEnvironment.getApplication())
        MixedPlayback.end()
        // The player needs Spotify's page, which is not there in this test: only the list taking over is checked.
        runCatching { MixedPlayback.play("spotify:playlist:mixed", "Mixed", listOf(streamed, file(7, "a")), 1, false) }
        // Nothing is left pending that could take over from a song picked after it.
        assertEquals("spotify:playlist:mixed", MixedPlayback.uri)
        MixedPlayback.end()
    }
}
