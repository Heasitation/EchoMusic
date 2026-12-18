@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

// AVRCP receivers commonly read TITLE and ARTIST. Only project a new title
// into the system session. Preserve playlist entries, IDs and Emby reporting.
internal class CarPlayer(private val source: Player) : ForwardingSimpleBasePlayer(source) {
    private var title: String? = null
    private var item: MediaItem? = null

    fun show(text: String?) {
        val track = if (text == null) null else source.currentMediaItem
        if (text == title && track == item) return
        item = track
        title = text
        invalidateState()
    }

    override fun getState(): State {
        val state = super.getState()
        val line = title?.takeIf { item == source.currentMediaItem && source.isPlaying } ?: return state
        val data = source.mediaMetadata
        val label = listOfNotNull(data.title, data.artist).filter { it.isNotBlank() }.joinToString(" · ")
        val projected = data.buildUpon().setTitle(line).setDisplayTitle(line).setArtist(label).build()
        return state.buildUpon().setPlaylist(state.timeline,state.currentTracks,projected).build()
    }
}

internal const val CAR_KEY = "lyrics.bluetooth"

internal fun Lyrics.carLine(at: Long): String? =
    rows.getOrNull(active(at))?.text?.replace('\n',' ')?.trim()?.takeIf { it.isNotEmpty() }

// Shared by the activity and background playback, including automatic next-track
// transitions after the activity has been destroyed.
internal class SongLyrics {
    val cache = android.util.LruCache<String,Lyrics>(32)
    private val mutex = Mutex()
    private val repo = LyricLibrary()
    var offset by androidx.compose.runtime.mutableLongStateOf(0L)

    suspend fun resolve(server: Emby, song: Entry, tag: Embedded?, online: Boolean,
                        metadata: suspend () -> JSONObject? = { null }): Lyrics? {
        val key = "${server.account.keyId}|${song.id}"
        return mutex.withLock {
            val cached = cache.get(key)
            if (cached?.timed == true || (cached != null && tag == null)) return@withLock cached
            val provider = server.origin(song.id)
            val local = tag?.takeIf { it.owner == server.account.keyId && it.song == song.id }
                ?.let { LyricParser.text(it.raw, "内嵌") }
            val result = if (local?.timed == true) local else {
                val remote = if (provider.local == null) repo.server(provider,server.raw(song.id),metadata()) else null
                if (remote?.timed == true || remote?.instrumental == true) remote
                else {
                    currentCoroutineContext().ensureActive()
                    val match = if (online) repo.online(song) else null
                    match?.takeIf { it.timed } ?: remote ?: local ?: match
                }
            }
            currentCoroutineContext().ensureActive()
            result?.let { cache.put(key,it) }
            result
        }
    }
}
