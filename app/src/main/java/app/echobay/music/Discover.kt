package app.echobay.music

import kotlinx.coroutines.*
import java.time.LocalDate
import kotlin.math.ln
import kotlin.random.Random

data class Discovery(
    val daily: List<Entry> = emptyList(),
    val picks: List<Entry> = emptyList(),
    val history: List<Entry> = emptyList(),
    val live: List<Entry> = emptyList(),
    val liveLabel: String = "服务商暂未提供公开榜单",
    val reason: String = "探索你的音乐库"
)

private fun Entry.artists() = artist.lowercase().split(" / ").filter(String::isNotBlank)

object Ranker {
    fun rank(recent: List<Entry>, history: List<Entry>, favorites: List<Entry>, matches: List<Entry>,
             explore: List<Entry>, seed: String): Discovery {
        val artistScores = mutableMapOf<String, Double>()
        val genreScores = mutableMapOf<String, Double>()
        val albums = mutableSetOf<String>()
        val heard = history.mapTo(mutableSetOf()) { it.id }
        val starred = favorites.mapTo(mutableSetOf()) { it.id }
        fun learn(song: Entry, weight: Double) {
            song.artists().forEach { artistScores[it] = (artistScores[it] ?: 0.0) + weight }
            song.genres.forEach { genreScores[it] = (genreScores[it] ?: 0.0) + weight }
            if (song.albumId.isNotBlank()) albums.add(song.albumId)
        }
        history.forEachIndexed { i, song ->
            learn(song, (1.0 + ln(1.0 + song.plays.coerceAtLeast(0))) / (1.0 + i / 12.0))
        }
        favorites.forEach { learn(it, 2.5) }
        val related = matches.mapTo(mutableSetOf()) { it.id }
        val pool = (matches + recent + explore + favorites + history)
            .filter { it.type.equals("Audio", true) }.distinctBy { it.id }
        fun score(s: Entry): Double {
            val artist = s.artists().maxOfOrNull { artistScores[it] ?: 0.0 } ?: 0.0
            val genre = s.genres.maxOfOrNull { genreScores[it] ?: 0.0 } ?: 0.0
            return 2.4 * ln(1 + artist) + 1.6 * ln(1 + genre) +
                (if (s.id in related) 2.8 else 0.0) + (if (s.albumId in albums) 1.2 else 0.0) +
                (if (s.id in starred || s.favorite) 1.0 else 0.0) -
                (if (s.id in heard || s.plays > 0) 3.5 else 0.0)
        }
        fun ordered(salt: String, jitter: Double): List<Entry> {
            val ranked = pool.map {
                it to score(it) + Random("$seed|$salt|${it.id}".hashCode()).nextDouble() * jitter
            }.sortedByDescending { it.second }.map { it.first }
            val count = mutableMapOf<String, Int>()
            return ranked.let { songs ->
                val first = mutableListOf<Entry>()
                val later = mutableListOf<Entry>()
                songs.forEach {
                    val key = it.artist.ifBlank { it.id }
                    val n = count.getOrDefault(key, 0)
                    count[key] = n + 1
                    if (n == 0) first.add(it) else later.add(it)
                }
                first + later
            }
        }
        val picks = ordered("taste", 1.8).take(minOf(12, (pool.size + 1) / 2))
        val mix = ordered("daily", 6.0)
        val fresh = mix.filterNot { it in picks.take(3) }
        val daily = (fresh + mix).distinctBy { it.id }.take(16)
        val reason = when {
            history.isNotEmpty() -> "根据最近播放和常听艺人"
            favorites.isNotEmpty() -> "根据你的收藏"
            else -> "从曲库开始探索"
        }
        return Discovery(daily, picks, history.take(12), reason = reason)
    }
}

private suspend fun <T> optional(load: suspend () -> T): T? = try { load() }
catch (cancel: CancellationException) { throw cancel }
catch (_: Exception) { null }

private suspend fun Emby.audio(path: String, args: Map<String, String>): List<Entry> {
    val data = request(path, mapOf("UserId" to account.user, "Fields" to "Genres",
        "IncludeItemTypes" to "Audio", "Limit" to "30", "EnableUserData" to "true") + args).getJSONArray("Items")
    return (0 until data.length()).mapNotNull { i ->
        val item = data.optJSONObject(i) ?: return@mapNotNull null
        // A session identified this exact ID as Audio; still reject conflicting video metadata.
        if (item.optString("Type").isBlank() && item.optString("Id") in args["Ids"].orEmpty().split(","))
            item.put("Type","Audio")
        if (item.isSong()) parse(item) else null
    }
}

// Only retain track IDs. Resolve them against the listener's own accessible library.
internal suspend fun Emby.activeSongs(): List<Entry> {
    val sessions = request("Sessions").getJSONArray("Items")
    val counts = mutableMapOf<String, Int>()
    for (i in 0 until sessions.length()) {
        val row = sessions.optJSONObject(i) ?: continue
        if (row.optString("UserId").isBlank() || row.optString("UserId") == account.user ||
            row.optJSONObject("PlayState")?.optBoolean("IsPaused") == true) continue
        val item = row.optJSONObject("NowPlayingItem") ?: continue
        val id = item.optString("Id")
        if (item.optString("Type") != "Audio" || !id.matches(Regex("[A-Za-z0-9_-]+"))) continue
        counts[id] = counts.getOrDefault(id, 0) + 1
    }
    if (counts.isEmpty()) return emptyList()
    val ids = counts.keys.sortedByDescending { counts[it] }.take(20)
    return audio("Users/${account.user}/Items", mapOf("Ids" to ids.joinToString(",")))
        .filter { it.id in ids }.sortedByDescending { counts[it.id] }
}

suspend fun Emby.discover(recent: List<Entry>, day: LocalDate = LocalDate.now()): Discovery = coroutineScope {
    val seed = "${account.keyId}:$day"
    val history = async { optional { load(Query(Kind.HISTORY), limit = 48).items }.orEmpty() }
    val favorites = async { optional { load(Query(Kind.FAVORITES), limit = 40).items }.orEmpty() }
    val live = async {
        leaves.filter { it.local == null }.map { src -> async {
            val songs = optional { src.activeSongs() }.orEmpty()
            if (sources.isEmpty()) songs else songs.map(src::scoped)
        } }.awaitAll().flatten()
    }
    val more = async { optional {
        if (local != null || sources.isNotEmpty()) return@optional load(Query(Kind.ALL),limit = 90).items
        audio("Users/${account.user}/Items", mapOf("Recursive" to "true", "SortBy" to "Random",
            "RandomSeed" to seed.hashCode().toString(), "Limit" to "64"))
    }.orEmpty() }
    val picks = (history.await().take(6) + favorites.await().take(6)).distinctBy { it.id }
    val anchor = picks.randomOrNull(Random(seed.hashCode()))
    val matches = async {
        if (anchor == null || local != null || sources.isNotEmpty()) emptyList() else optional { audio("Songs/${anchor.id}/InstantMix", emptyMap()) }
            .orEmpty().ifEmpty { optional { audio("Items/${anchor.id}/Similar", emptyMap()) }.orEmpty() }
    }
    var chart = live.await()
    var source = "同服正在播放"
    if (chart.isEmpty()) {
        val playlist = optional { load(Query(Kind.PLAYLISTS), limit = 64).items }.orEmpty().firstOrNull {
            Regex("大家都在听|热歌榜|热播榜|热听榜|热门歌曲|流行榜|飙升榜|Top 50|Trending", RegexOption.IGNORE_CASE).containsMatchIn(it.title)
        }
        if (playlist != null) {
            chart = optional { load(Query(Kind.PLAYLIST, playlist.id), limit = 15).items }.orEmpty().filter { it.type == "Audio" }
            source = "服务歌单 · ${playlist.title}"
        }
    }
    if (chart.isEmpty()) source = ""
    Ranker.rank(recent, history.await(), favorites.await(), matches.await(), more.await(), seed)
        .copy(live = chart.take(12), liveLabel = source)
}
