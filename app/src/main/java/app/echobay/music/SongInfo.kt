package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal suspend fun Emby.metadata(id: String): JSONObject? = try {
    request("Users/${account.user}/Items/$id", mapOf("Fields" to "MediaSources,MediaStreams,People,Genres,Overview"))
} catch (e: CancellationException) { throw e }
catch (_: Exception) { null }

private fun JSONObject.field(key: String) = if (isNull(key)) "" else optString(key).trim()
private fun JSONObject.names(key: String): List<String> {
    val rows = optJSONArray(key) ?: return emptyList()
    return List(rows.length()) { rows.optJSONObject(it)?.field("Name") ?: rows.optString(it) }.filter { it.isNotBlank() }
}

class SongInfo(val item: JSONObject = JSONObject(), val artist: JSONObject? = null, local: TrackSignal? = null) {
    private val signal = local ?: TrackSignal.from(item)
    val artistId = (item.optJSONArray("ArtistItems") ?: item.optJSONArray("AlbumArtists"))?.optJSONObject(0)
        ?.field("Id")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]+")) }
    fun photo(api: Emby) = artist?.takeIf { it.field("Id").isNotBlank() }?.let { api.parse(it) }

    private fun pointer(song: Entry) = song.format.equals("strm",true) || item.strm() || item.audioSource()?.strm() == true

    fun sizeLabel(song: Entry): String {
        if (pointer(song)) return "未知"
        return fileSize(signal.bytes.takeIf { it > 0 } ?: song.signal.bytes).ifBlank { "未知" }
    }

    internal fun grade(song: Entry) = signal.fillFrom(song.signal).grade

    fun original(song: Entry): String {
        val data = signal.fillFrom(song.signal)
        val estimate = if (pointer(song)) 0 else averageBits(data.bytes,song.duration)
        val bits = data.bitrate.takeIf { it > 0 && !(data.estimated && pointer(song)) } ?: estimate
        return buildList {
            val codec = data.codec.ifBlank { song.format }.uppercase()
            if (codec.isNotBlank() && codec !in setOf("STRM","UNKNOWN","NULL")) add(codec)
            if (data.depth > 0) add("${data.depth} bit")
            rate(data.rate)?.let { add(it) }
            channelLabel(data.channels)?.let { add(it) }
            if (bits >= 1000) add((if (data.bitrate <= 0 || data.estimated) "约 " else "") + "${bits/1000} kbps")
        }.joinToString(" · ")
    }

    fun rows(song: Entry, lyrics: Lyrics?): Map<String,String> {
        val rows = linkedMapOf("专辑" to song.album,"年份" to item.field("ProductionYear"),
            "曲序" to item.optInt("IndexNumber",song.number).takeIf { it > 0 }?.toString().orEmpty(),
            "时长" to song.duration.takeIf { it > 0 }?.let { durationString(it) }.orEmpty(),
            "文件大小" to sizeLabel(song),
            "流派" to item.names("Genres").ifEmpty { song.genres }.joinToString(" / "),
            "音源规格" to grade(song)?.description.orEmpty(),
            "原曲音频" to original(song),
            "听过" to (item.optJSONObject("UserData")?.optInt("PlayCount") ?: song.plays).takeIf { it > 0 }?.let { "$it 次" }.orEmpty())
        val credits = mutableMapOf<String,MutableSet<String>>()
        fun add(role: String, name: String) {
            if (name.isNotBlank()) credits.getOrPut(role) { linkedSetOf() }.add(name)
        }
        item.names("Composers").forEach { add("作曲",it) }
        val people = item.optJSONArray("People")
        for (i in 0 until (people?.length() ?: 0)) {
            val person = people?.optJSONObject(i) ?: continue
            val role = when (person.field("Role").ifBlank { person.field("Type") }.lowercase()) {
                "composer", "作曲" -> "作曲"
                "lyricist", "作词" -> "作词"
                "arranger", "编曲" -> "编曲"
                "producer", "制作人" -> "制作人"
                "writer", "songwriter" -> "词曲作者"
                else -> continue
            }
            add(role,person.field("Name"))
        }
        lyrics?.credits?.forEach { (k,v) -> add(k,v) }
        credits.forEach { (k,v) -> rows[k] = v.joinToString(" / ") }
        return rows.filterValues { it.isNotBlank() }
    }
}

@Composable internal fun SongSize(model: MusicModel, song: Entry, server: Emby? = model.api) {
    val known = model.infoFor(song,server).sizeLabel(song)
    val playing = if (server === model.playbackApi) model.current?.id == song.id else model.browsingCurrentId == song.id
    var fetched by remember(server,song.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(server,song.id,playing,known) {
        if (server != null && !playing && known == "未知" && model.supportsQuality(song,server)) {
            val item = server.origin(song.id).metadata(server.raw(song.id)) ?: return@LaunchedEffect
            fetched = SongInfo(item).sizeLabel(song)
        }
    }
    val label = if (known == "未知") fetched ?: known else known
    if (label != "未知") Line("文件大小　$label",14,Soft,modifier = Modifier.padding(horizontal = 24.dp,vertical = 4.dp))
}

@Composable fun SongDetails(model: MusicModel, song: Entry) {
    val info = model.infoFor(song)
    val lyrics = model.lyricsFor(song)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Cover(song, Modifier.size(64.dp))
            Column(Modifier.padding(start = 15.dp)) {
                Line(song.title,21,bold = true)
                Line(song.artist,15,Soft)
            }
        }
        model.playbackApi?.takeIf { it.sources.isNotEmpty() }?.let {
            Line("来源　" + it.label(song.id), 14, Accent)
        }
        info.rows(song, lyrics).filterNot { it.key == "文件大小" && it.value == "未知" }.forEach { (label,value) ->
            Row(Modifier.fillMaxWidth()) {
                Line(label, 14, Soft, modifier = Modifier.width(86.dp))
                Text(value, color = White, fontSize = 15.sp)
            }
        }
        val artist = info.artist
        if (artist != null && artist.field("Name").isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                model.playbackApi?.origin(song.id)?.let { provider ->
                    info.photo(provider)?.let { artist -> artist.copy(artwork = artist.artwork?.let(provider::coverUrl)) }
                }?.let { Cover(it, Modifier.size(46.dp), circular = true) }
                Column(Modifier.padding(start = 12.dp)) {
                    Line(artist.field("Name"),18,bold = true)
                    if (artist.optInt("SongCount") > 0) Line("${artist.optInt("SongCount")} 首歌曲",14,Soft)
                }
            }
            val bio = artist.field("Overview").replace(Regex("<[^>]*>"),"").trim()
            if (bio.isNotBlank()) Text(bio,color = Soft,fontSize = 15.sp,lineHeight = 24.sp)
        }
    }
}
