// @file MixedPlayback.kt
// @brief Play a Spotify playlist with the phone's links and files among its songs, in the order shown.
package com.music.spotui.di

import com.music.spotui.data.local.LocalFileMatch
import com.music.spotui.data.local.LocalFileMatch.isDeviceFile
import com.music.spotui.data.local.LocalMusic
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.data.local.MixedNavigator
import com.music.spotui.data.local.MixedOrder
import com.music.spotui.data.local.MixedRow
import com.music.spotui.data.offline.OfflineStore
import kotlinx.coroutines.launch

/**
 * A Spotify playlist played with the items this phone keeps under it, in the mixed order (as the
 * PC version's mixed playlists). Spotify plays its songs in that order (the engine is given it, so
 * its own next and previous follow it between two Spotify songs); where phone rows come in between,
 * the local player plays them and Spotify goes on after them. A local file of the playlist that is on
 * this phone plays there too, and so do the downloaded songs when Spotify cannot stream (no
 * connection, or the data saver), as in a list that is not mixed. Which player plays which row on every
 * move is [MixedNavigator]'s; this carries it out. Shuffle is the list's own: the engine plays the
 * shuffled order with its shuffle off.
 */
object MixedPlayback {
    /** [files]: what the local player plays for the playlist's own rows marked for it, by row key. */
    private class Session(val uri: String, val name: String, val shown: List<MixedRow>, val files: Map<String, LocalTrack>, val nav: MixedNavigator, var shuffle: Boolean) {
        /** The run the local player was given last. */
        var run: List<LocalTrack> = emptyList()
    }

    @Volatile private var session: Session? = null

    /** The list playing mixed, if any. */
    val uri: String? get() = session?.uri

    private fun repeatAll() = SongPlayer.repeatMode.value == 1

    /** [shown]'s row at [picked] plays (the list as shown, in [uri] named [name]); [shuffle]: in random order from it. */
    fun play(uri: String, name: String, shown: List<MixedRow>, picked: Int, shuffle: Boolean) {
        if (shown.isEmpty()) return
        if (shown.none { it is MixedRow.Spotify && it.song.isDeviceFile }) return start(uri, name, shown, picked, shuffle, emptyMap())
        app.myspoti.host.android.MyspotiRuntime.scope.launch {
            start(uri, name, shown, picked, shuffle, LocalMusic.tracks(Graph.app).associateBy { LocalFileMatch.key(it) })
        }
    }

    private fun start(uri: String, name: String, shown: List<MixedRow>, picked: Int, shuffle: Boolean, deviceFiles: Map<String, LocalTrack>) {
        val offline = !OfflineStore.isOnline(Graph.app)
        val files = shown.filterIsInstance<MixedRow.Spotify>().mapNotNull { r ->
            val file = deviceFiles[r.song.url] ?: if (offline) OfflineStore.tracks[r.song.spotifyTrackId]?.let(OfflineStore::toLocalTrack) else null
            file?.let { r.key to it }
        }.toMap()
        val playable = MixedOrder.playable(shown, offline) { it.key in files }
        // Nothing of the list can play now: the row picked is asked of its player as it is (the data saver says so there).
        val list = playable.ifEmpty { shown }
        val at = MixedOrder.playFrom(shown, list, picked.coerceIn(0, shown.lastIndex))
        if (offline && list.size < shown.size)
            android.widget.Toast.makeText(Graph.app, Graph.app.getString(app.myspoti.engine.R.string.offline_only_downloaded, list.size, shown.size), android.widget.Toast.LENGTH_SHORT).show()
        val s = Session(uri, name, list, files, MixedNavigator(if (shuffle) MixedOrder.shuffled(list, at) else list, ::repeatAll), shuffle)
        session = s
        carryOut(s, s.nav.start(if (shuffle) 0 else at))
    }

    /** Something else plays (another list, a phone file): this list no longer steers the players. */
    fun end() { session = null }

    private fun carryOut(s: Session, action: MixedNavigator.Action?, positionMs: Long = 0L): Boolean {
        when (action) {
            null -> return false
            is MixedNavigator.Action.PlayRun -> {
                s.run = MixedOrder.localRun(s.nav.rows, action.start).map { r ->
                    when (r) {
                        is MixedRow.Local -> r.item.toTrack()
                        is MixedRow.Spotify -> s.files.getValue(r.key)
                    }
                }
                LocalPlayer.play(s.run, action.offset, context = s.name, contextUri = s.uri, startMs = positionMs)
            }
            is MixedNavigator.Action.PlaySpotify -> {
                val song = (s.nav.rows[action.index] as MixedRow.Spotify).song
                SongPlayer.registerContextName(s.uri, s.name)
                // The order given is already the list's (shuffled or not): the engine's own shuffle would mix it again.
                SongPlayer.playSong(song.url, contextUri = s.uri, order = MixedOrder.spotifyOrder(s.nav.rows).map { "spotify:track:" + it.song.spotifyTrackId },
                    positionMs = positionMs.takeIf { it > 0 }, askExtensions = false, engineShuffleOff = true)
            }
        }
        return true
    }

    /** The local player's place in its run, kept by the navigator (its own Next and Previous move it). */
    private fun syncLocal(s: Session) {
        if (s.nav.runStart != null && LocalPlayer.active.value) s.nav.localMoved(MixedOrder.runRow(s.run, LocalPlayer.current(), LocalPlayer.upcoming().map { it.second }))
    }

    /**
     * Spotify moved on to [trackId] in [contextUri] (main thread). True: phone rows come first, the
     * local player plays them now and Spotify waits.
     */
    fun engineMoved(contextUri: String, trackId: String): Boolean {
        val s = session ?: return false
        if (contextUri != s.uri) { end(); return false }
        val played = carryOut(s, s.nav.engineMoved(trackId))
        if (s.nav.over) end()
        return played
    }

    /** Next with Spotify playing (app, notification, headphones). True: a phone row comes next and plays now. */
    fun next(): Boolean {
        val s = session ?: return false
        return carryOut(s, s.nav.next())
    }

    /**
     * Previous with either player playing (app, notification, headphones). True: the row before is in
     * the other player and plays there now. False: the player playing restarts the song or goes back itself.
     */
    fun previous(): Boolean {
        val s = session ?: return false
        val local = s.nav.runStart != null
        if (local != LocalPlayer.active.value) return false
        syncLocal(s)
        return carryOut(s, s.nav.previous(if (local) LocalPlayer.position() else SongPlayer.getCurrentPosition()))
    }

    /** The local player came to the end of a run (it ended, or Next). True: the list goes on from here. */
    fun runEnded(): Boolean {
        val s = session ?: return false
        if (s.nav.runStart == null) return false
        val action = s.nav.runEnded() ?: run { end(); return false }
        return carryOut(s, action)
    }

    /** A phone list or file starts in the local player ([contextUri]): not this list's run, so it ends. */
    fun localStarted(contextUri: String) {
        if (session?.uri != contextUri) end()
    }

    /** The shuffle to show while [contextUri] (or, without one, anything) plays mixed; null: the player's own. */
    fun shuffleShown(contextUri: String? = null): Boolean? = session?.takeIf { contextUri == null || it.uri == contextUri }?.shuffle

    /**
     * Shuffle turned on or off while the list plays: the rows after the current one are mixed (or put
     * back in the list's order) and the song playing goes on from where it is. False: not playing mixed.
     */
    fun setShuffle(on: Boolean): Boolean {
        val s = session ?: return false
        if (on == s.shuffle) return true
        syncLocal(s)
        val local = s.nav.runStart != null && LocalPlayer.active.value
        val positionMs = if (local) LocalPlayer.position() else SongPlayer.getCurrentPosition()
        val playing = s.nav.current
        s.shuffle = on
        carryOut(s, s.nav.reorder(if (on) listOf(playing) + (s.shown - playing).shuffled() else s.shown), positionMs)
        return true
    }
}
