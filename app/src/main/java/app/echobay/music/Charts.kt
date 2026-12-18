package app.echobay.music

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.Normalizer
import java.util.concurrent.TimeUnit

data class ChartEntry(val title: String, val artist: String)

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

class PublicCharts(private val http: OkHttpClient = Network.base,
                   private val feeds: List<Pair<String, String>> = listOf(
                       "Apple Music 中国区" to "https://rss.marketingtools.apple.com/api/v2/cn/music/most-played/50/songs.json",
                       "iTunes 中国区" to "https://itunes.apple.com/cn/rss/topsongs/limit=50/json")) {
    private val client = http.newBuilder().callTimeout(7, TimeUnit.SECONDS).build()
    private var cached: Pair<String,List<ChartEntry>>? = null
    private var until = 0L

    companion object {
        fun parse(raw: String): List<ChartEntry> {
            val feed = JSONObject(raw).getJSONObject("feed")
            val rows = feed.optJSONArray("results") ?: feed.getJSONArray("entry")
            return (0 until minOf(50,rows.length())).mapNotNull {
                val o = rows.optJSONObject(it) ?: return@mapNotNull null
                val name = o.optString("name").ifBlank { o.optJSONObject("im:name")?.optString("label").orEmpty() }
                val artist = o.optString("artistName").ifBlank { o.optJSONObject("im:artist")?.optString("label").orEmpty() }
                if (name.isBlank() || artist.isBlank()) null else ChartEntry(name,artist)
            }.distinct()
        }
    }

    suspend fun chart(): Pair<String,List<ChartEntry>>? = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() < until) return@withContext cached
        for ((label, url) in feeds) {
            ensureActive()
            val songs = runCatching {
                client.newCall(Request.Builder().url(url).build()).execute().use {
                    val body = it.body
                    if (it.isSuccessful && body != null && body.contentLength() <= 1_000_000 &&
                        !body.source().request(1_000_001)) parse(body.string()) else emptyList()
                }
            }.getOrNull().orEmpty()
            if (songs.isNotEmpty()) {
                until = System.currentTimeMillis() + 6 * 3600_000L
                cached = label to songs
                break
            }
        }
        cached
    }

    suspend fun resolve(api: Emby, sample: List<Entry>, show: (List<Entry>,String) -> Unit) {
        val (label, tracks) = chart() ?: return
        val found = withContext(Dispatchers.Default) {
            tracks.associateWith { it.match(sample) }.toMutableMap()
        }
        fun publish() {
            val list = tracks.mapNotNull { found[it] }.distinctBy { it.id }.take(12)
            if (list.isNotEmpty()) show(list, label)
        }
        publish()
        var failures = 0
        for (track in tracks) {
            currentCoroutineContext().ensureActive()
            if (found[track] == null) {
                val result = try {
                    api.load(Query(Kind.SEARCH, track.title),limit = 22).items
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if ((e is ApiFailure && e.status in setOf(401,403,429)) || ++failures >= 2) break
                    continue
                }
                failures = 0
                found[track] = track.match(result)
                if (found[track] != null) publish()
                delay(360)
            }
            val rank = tracks.takeWhile { it != track } + track
            if (rank.mapNotNull { found[it]?.id }.distinct().size >= 12) break
        }
    }
}
