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

class SongInfo(val item: JSONObject = JSONObject(), val artist: JSONObject? = null) {
    val artistId = (item.optJSONArray("ArtistItems") ?: item.optJSONArray("AlbumArtists"))?.optJSONObject(0)
        ?.field("Id")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]+")) }
    fun photo(api: Emby) = artist?.takeIf { it.field("Id").isNotBlank() }?.let { api.parse(it) }

    fun sizeLabel(song: Entry): String {
        if (song.format.equals("strm",true) || item.strm() || item.audioSource()?.strm() == true) return "未知"
        return fileSize(item.audioBytes().takeIf { it > 0 } ?: song.signal.bytes).ifBlank { "未知" }
    }

    fun rows(song: Entry, lyrics: Lyrics?): Map<String,String> {
        val source = item.audioSource()
        val streams = source?.optJSONArray("MediaStreams") ?: item.optJSONArray("MediaStreams")
        val audio = (0 until (streams?.length() ?: 0)).mapNotNull { streams?.optJSONObject(it) }
            .firstOrNull { it.field("Type") == "Audio" }
        val quality = listOfNotNull(audio?.field("Codec")?.uppercase()?.ifBlank { song.format } ?: song.format,
            audio?.optInt("BitDepth")?.takeIf { it > 0 }?.let { "$it bit" },
            audio?.optInt("SampleRate")?.takeIf { it > 0 }?.let { "${it/1000.0} kHz" },
            (audio?.optInt("BitRate")?.takeIf { it > 0 } ?: source?.optInt("Bitrate"))?.takeIf { it > 0 }?.let { "${it/1000} kbps" },
            audio?.optInt("Channels")?.takeIf { it > 0 }?.let { "$it 声道" })
        val rows = linkedMapOf("专辑" to song.album,"年份" to item.field("ProductionYear"),
            "曲序" to item.optInt("IndexNumber",song.number).takeIf { it > 0 }?.toString().orEmpty(),
            "时长" to song.duration.takeIf { it > 0 }?.let { durationString(it) }.orEmpty(),
            "文件大小" to sizeLabel(song),
            "流派" to item.names("Genres").ifEmpty { song.genres }.joinToString(" / "),
            "原曲音频" to quality.filter(String::isNotBlank).joinToString(" · "),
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

@Composable internal fun SongSize(model: MusicModel, song: Entry) {
    val server = model.api
    val known = model.infoFor(song).sizeLabel(song)
    val playing = model.current?.id == song.id
    var fetched by remember(server,song.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(server,song.id,playing,known) {
        if (server != null && !playing && known == "未知" && model.supportsQuality(song)) {
            val item = server.origin(song.id).metadata(server.raw(song.id)) ?: return@LaunchedEffect
            fetched = SongInfo(item).sizeLabel(song)
        }
    }
    val label = if (known == "未知") fetched ?: known else known
    Line("文件大小　$label",14,Soft,modifier = Modifier.padding(horizontal = 24.dp,vertical = 4.dp))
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
        model.api?.takeIf { it.sources.isNotEmpty() }?.let {
            Line("来源　" + it.label(song.id), 14, Accent)
        }
        info.rows(song, lyrics).forEach { (label,value) ->
            Row(Modifier.fillMaxWidth()) {
                Line(label, 14, Soft, modifier = Modifier.width(86.dp))
                Text(value, color = White, fontSize = 15.sp)
            }
        }
        val artist = info.artist
        if (artist != null && artist.field("Name").isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                model.api?.let { info.photo(it.origin(song.id)) }?.let { Cover(it, Modifier.size(46.dp), circular = true) }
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
