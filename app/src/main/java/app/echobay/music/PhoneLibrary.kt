package app.echobay.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore.Audio.Media as Audio
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val audioPermission get() = if (Build.VERSION.SDK_INT >= 33)
    Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
internal fun Context.canReadSongs() = checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED
internal fun audioUri(id: String): Uri = ContentUris.withAppendedId(Audio.EXTERNAL_CONTENT_URI, id.toLong())

class PhoneLibrary(private val app: TideApp) {
    private val prefs get() = app.prefs
    private val gate = Mutex()
    // A scan finishing after invalidate() can only populate its old snapshot.
    private class Snapshot { var songs: List<Entry>? = null } // guarded by gate
    @Volatile private var snapshot = Snapshot()
    private val probes = Mutex()
    // A refresh can reuse a MediaStore ID. In-flight reads may only populate
    // the cache they started with. Rows observe the generation, not every insert.
    internal class Headers {
        private val signals = android.util.LruCache<String,TrackSignal>(512)
        operator fun get(id: String): TrackSignal? = signals.get(id)
        internal fun remember(id: String, signal: TrackSignal) { signals.put(id,signal) }
    }
    internal var headers by mutableStateOf(Headers())
        private set
    fun invalidate() {
        snapshot = Snapshot()
        headers = Headers()
    }

    // Serialize local header reads and reuse them for both rows and details.
    suspend fun inspect(id: String): TrackSignal? {
        val cache = headers
        return cache.get(id) ?: probes.withLock {
            if (cache !== headers) return@withLock null
            cache.get(id) ?: readLocalSignal(app,id)?.takeIf { cache === headers }?.also { cache.remember(id,it) }
        }
    }

    private fun scan(): List<Entry> {
        val columns = arrayOf(Audio._ID, Audio.TITLE, Audio.ARTIST, Audio.ALBUM, Audio.ALBUM_ID,
            Audio.DURATION, Audio.TRACK, Audio.DISPLAY_NAME, Audio.MIME_TYPE, Audio.SIZE)
        val where = "${Audio.IS_MUSIC} != 0 AND ${Audio.IS_RINGTONE} = 0 AND ${Audio.IS_ALARM} = 0 AND ${Audio.IS_NOTIFICATION} = 0" +
            if (Build.VERSION.SDK_INT >= 29) " AND ${Audio.IS_PENDING} = 0" else ""
        val rows = app.contentResolver.query(Audio.EXTERNAL_CONTENT_URI, columns, where, null,
            "${Audio.DATE_ADDED} DESC, ${Audio._ID} DESC") ?: throw ApiFailure(Issue("F03","无法读取手机音乐库"))
        return rows.use {
            buildList {
                fun text(n: Int) = rows.getString(n).orEmpty().takeUnless { it == "<unknown>" }.orEmpty()
                while (rows.moveToNext()) {
                    val id = rows.getLong(0).toString()
                    val albumId = rows.getLong(4).takeIf { it > 0 }?.toString().orEmpty()
                    val file = text(7)
                    if (text(8).startsWith("video/")) continue
                    add(Entry(id, text(1).ifBlank { file.substringBeforeLast('.').ifBlank { "未命名" } },
                        text(2), text(3), albumId.takeIf { it.isNotEmpty() }?.let {
                            "content://media/external/audio/albumart/$it"
                        }, rows.getLong(5), false, file.substringAfterLast('.', "").uppercase(),
                        "Audio", rows.getInt(6) % 1000, albumId, signal = TrackSignal(
                            codec = when (text(8)) {
                                "audio/flac", "audio/x-flac" -> "FLAC"
                                "audio/alac", "audio/x-alac" -> "ALAC"
                                "audio/eac3-joc" -> "EAC3-JOC"
                                else -> ""
                            },
                            bitrate = averageBits(rows.getLong(9),rows.getLong(5)),
                            estimated = true,bytes = rows.getLong(9).coerceAtLeast(0))))
                }
            }
        }
    }

    private fun history() = prefs.getString("phone.history", "").orEmpty().split(',').filter { it.isNotEmpty() }
    private fun historySongs(songs: List<Entry>): List<Entry> {
        val recent = history()
        if (recent.isEmpty()) return emptyList()
        // Index only the songs in the last 500 plays. Deleted files drop out in mapNotNull.
        val wanted = recent.toHashSet()
        val matches = songs.filter { it.id in wanted }.associateBy { it.id }
        return recent.mapNotNull(matches::get)
    }

    fun played(id: String) {
        prefs.edit().putString("phone.history", (listOf(id) + history()).distinct().take(500).joinToString(",")).apply()
    }
    private fun likes() = prefs.getStringSet("phone.favorites",emptySet()).orEmpty()
    fun favorite(id: String, set: Boolean) {
        prefs.edit().putStringSet("phone.favorites", if (set) likes() + id else likes() - id).apply()
    }

    suspend fun load(query: Query, offset: Int, limit: Int): Page = withContext(Dispatchers.IO) {
        if (!app.canReadSongs()) throw ApiFailure(Issue("F01","请在我的唱片中授权读取本地音乐"))
        val songs = gate.withLock {
            val current = snapshot
            current.songs ?: scan().also { current.songs = it }
        }
        val stars = likes()
        val list = when (query.kind) {
            Kind.LOCAL, Kind.ALL, Kind.RECENT -> songs
            Kind.FAVORITES -> songs.filter { it.id in stars }
            Kind.HISTORY -> historySongs(songs)
            Kind.SEARCH -> songs.filter { it.title.contains(query.key,true) || it.album.contains(query.key,true) ||
                it.artist.contains(query.key,true) }
            Kind.ALBUMS, Kind.NEW_ALBUMS -> songs.filter { it.albumId.isNotBlank() }.distinctBy { it.albumId }.map {
                it.copy(id = it.albumId, type = "MusicAlbum", title = it.album.ifBlank { "未知专辑" })
            }
            Kind.ALBUM -> songs.filter { it.albumId == query.key }.sortedBy { it.number }
            Kind.ARTISTS -> songs.filter { it.artist.isNotBlank() }.distinctBy { it.artist }.map {
                it.copy(id = it.artist, type = "MusicArtist", title = it.artist, artist = "")
            }
            Kind.ARTIST -> songs.filter { it.artist == query.key }
            Kind.PLAYLISTS, Kind.SAVED_PLAYLISTS, Kind.PLAYLIST -> emptyList()
        }
        val slice = list.subList(offset.coerceAtMost(list.size), (offset + limit).coerceAtMost(list.size))
        Page(slice.map { if (it.type == "Audio" && it.id in stars) it.copy(favorite = true) else it },list.size,
            when {
                list.isNotEmpty() -> null
                query.kind in setOf(Kind.LOCAL, Kind.ALL, Kind.RECENT) -> "手机里还没有音乐，添加到 Music 文件夹后下拉刷新"
                query.kind == Kind.PLAYLISTS -> "选择 Emby 服务可浏览服务商歌单"
                else -> null
            })
    }
}
