package app.echobay.music

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.Normalizer
import java.io.File
import java.util.concurrent.TimeUnit

data class ChartEntry(val title: String, val artist: String, val image: String? = null)

private fun compact(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
private fun performers(value: String) = value.split(Regex("(?i)\\s+(?:feat\\.?|ft\\.?|x)\\s+|[、,，/&＆;]"))
    .map(::compact).filter(String::isNotEmpty).toSet()

fun ChartEntry.match(candidates: List<Entry>): Entry? {
    val key = compact(title)
    val singers = performers(artist)
    if (key.isBlank() || singers.isEmpty()) return null
    return candidates.asSequence().filter { it.type == "Audio" && compact(it.title) == key }
        .map { it to performers(it.artist).intersect(singers).size }
        .filter { it.second > 0 }.maxByOrNull { it.second }?.first
}

data class ChartBoard(val name: String, val tracks: List<ChartEntry>, val stale: Boolean = false)

class PublicCharts(private val http: OkHttpClient = Network.base,
                   private val feeds: List<Pair<String, String>> = listOf(
                       "Apple Music · 中国" to "https://rss.marketingtools.apple.com/api/v2/cn/music/most-played/50/songs.json",
                       "iTunes · 台湾" to "https://itunes.apple.com/tw/rss/topsongs/limit=50/json",
                       "Deezer" to "https://api.deezer.com/chart/0/tracks?limit=50",
                       "Apple Music · 美国" to "https://rss.marketingtools.apple.com/api/v2/us/music/most-played/50/songs.json",
                       "Apple Music · 日本" to "https://rss.marketingtools.apple.com/api/v2/jp/music/most-played/50/songs.json"),
                   private val folder: File? = null) {
    private val client = http.newBuilder().followRedirects(true).followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build()

    companion object {
        fun parse(raw: String): List<ChartEntry> {
            val root = JSONObject(raw)
            val feed = root.optJSONObject("feed") ?: root
            val rows = feed.optJSONArray("results") ?: feed.optJSONArray("entry") ?: feed.optJSONArray("data")
                ?: return emptyList()
            return (0 until minOf(50,rows.length())).mapNotNull {
                val o = rows.optJSONObject(it) ?: return@mapNotNull null
                val name = o.optString("name").ifBlank { o.optJSONObject("im:name")?.optString("label").orEmpty() }
                    .ifBlank { o.optString("title") }
                val artist = o.optString("artistName").ifBlank { o.optJSONObject("im:artist")?.optString("label").orEmpty() }
                    .ifBlank { o.optJSONObject("artist")?.optString("name").orEmpty() }
                val images = o.optJSONArray("im:image")
                val art = o.optString("artworkUrl100")
                    .ifBlank { images?.optJSONObject(images.length()-1)?.optString("label").orEmpty() }
                    .ifBlank { o.optJSONObject("album")?.optString("cover_medium").orEmpty() }
                    .takeIf { it.startsWith("https://") }?.replace("100x100bb.jpg","300x300bb.jpg")
                if (name.isBlank() || artist.isBlank()) null else ChartEntry(name,artist,art)
            }.distinctBy { it.title to it.artist }
        }
    }

    // Cache only public metadata. Never query a listener's library while building these shelves.
    suspend fun boards(force: Boolean = false, publish: (List<ChartBoard>) -> Unit) = coroutineScope {
        val results = mutableMapOf<String,ChartBoard>()
        fun send(board: ChartBoard) {
            results[board.name] = board
            publish(feeds.mapNotNull { results[it.first] })
        }
        for ((label,url) in feeds) launch {
            val file = folder?.let { File(it,digest(url)+".json") }
            val saved = withContext(Dispatchers.IO) {
                runCatching { file?.takeIf { it.isFile }?.let { parse(it.readText()) } }.getOrNull().orEmpty()
            }
            val fresh = file != null && System.currentTimeMillis()-file.lastModified() in 0..21_600_000L
            if (saved.isNotEmpty()) {
                send(ChartBoard(label,saved,!fresh))
                if (!force && fresh) return@launch
            }
            val tracks = withContext(Dispatchers.IO) {
                runCatching {
                    client.newCall(Request.Builder().url(url).build()).execute().use {
                        val body = it.body
                        if (!it.isSuccessful || body == null || body.contentLength() > 1_000_000 ||
                            body.source().request(1_000_001)) return@use emptyList()
                        val raw = body.string()
                        val list = parse(raw)
                        if (list.isNotEmpty() && file != null) runCatching {
                            file.parentFile?.mkdirs()
                            val tmp = File(file.path+".tmp")
                            tmp.writeText(raw)
                            tmp.renameTo(file)
                        }
                        list
                    }
                }.getOrNull().orEmpty()
            }
            if (tracks.isNotEmpty()) send(ChartBoard(label,tracks))
        }
    }
}

internal suspend fun Emby.findTrack(track: ChartEntry): Entry? {
    val rows = load(Query(Kind.SEARCH,track.title.trim()),limit = 100).items
    return track.match(rows)
}
