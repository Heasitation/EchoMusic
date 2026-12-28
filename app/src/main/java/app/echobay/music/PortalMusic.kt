package app.echobay.music

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

internal fun knownPortal(base: String) = base.toHttpUrlOrNull()?.host == "ccemby.eu.org"
// Keep old route-per-song snapshots out of both individual and mixed libraries.
internal const val PORTAL_CACHE_SUFFIX = "|portal-tracks-v3"
internal val Emby.libraryCacheKey get() = if (leaves.any { it.account.portalMusic })
    account.keyId + PORTAL_CACHE_SUFFIX else account.keyId

// Match the entire label. A song such as “线路上的风景” is a real track.
private val routeLabel = Regex("""(?:线路|線路)\s*[0-9０-９零〇一二三四五六七八九十百两]+""")
private val validId = Regex("[a-zA-Z0-9_-]+")
private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()
private fun JSONObject.rows(key: String) = optJSONArray(key)?.let { a ->
    (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}.orEmpty()

// The portal paginates music collections, not tracks. Keep separate positions
// for the server page and the flattened list, including partial collections.
internal class PortalMusic(private val api: Emby) {
    private val mutex = Mutex()
    private class Results {
        var page = 1
        var more = true
        val pending = java.util.ArrayDeque<JSONObject>()
        val seen = hashSetOf<String>()
        val ids = hashSetOf<String>()
        val tracks = mutableListOf<Entry>()
    }
    private val results = linkedMapOf<Query,Results>()

    // Only passive, unfiltered page one is identical between the home shelf
    // and resource probe. A lines update replaces the account snapshot.
    private class Read(val owner: Account, val task: Deferred<JSONObject>, var readers: Int = 0)
    private var first: Read? = null

    private suspend fun firstPage(): JSONObject {
        currentCoroutineContext().ensureActive()
        val read = synchronized(this) {
            val owner = api.account
            val active = first?.takeIf { it.owner === owner && !it.task.isCompleted }
                ?: Read(owner, CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
                    catalog(1)
                }).also { first = it }
            active.readers++
            active
        }
        try {
            // Both consumers only read the JSON and maintain separate cursors.
            return read.task.await()
        } finally {
            val last = synchronized(this) {
                read.readers--
                val empty = read.readers == 0
                if (empty && first === read) first = null
                empty
            }
            if (last) read.task.cancel()
        }
    }

    suspend fun catalog(page: Int, keyword: String = ""): JSONObject {
        val params = mutableMapOf("category" to "MUSIC","page" to page.toString(),"limit" to "60")
        if (keyword.isNotBlank()) params["q"] = keyword
        return api.portalRequest("api/user/media",params)
    }

    private suspend fun detail(row: JSONObject): JSONObject =
        if (row.rows("sources").isNotEmpty()) row
        else api.portalRequest("api/user/media/${row.text("id")}").getJSONObject("item")

    private suspend fun expand(row: JSONObject, result: Results) = append(row,detail(row),result)

    private fun append(row: JSONObject, item: JSONObject, result: Results) {
        val id = row.text("id")
        if (item.text("id").ifEmpty { id } != id || !item.music() || item.optBoolean("locked")) return
        val title = item.text("title").ifEmpty { row.text("title") }
        val sources = item.rows("sources")
        if (item.has("sources") && sources.isEmpty()) return
        // A media item can hold alternate routes for one song or a collection
        // of distinct tracks. Never group across parent IDs or by song title.
        val routes = sources.mapNotNull { source ->
            val label = source.text("name").ifBlank { source.text("title") }
            val sourceId = source.text("id")
            if (source.optBoolean("locked") || !validId.matches(sourceId) || !routeLabel.matches(label)) null
            else PortalRoute("ep_$sourceId",label)
        }.distinctBy { it.id }
        var routeAdded = false
        for (source in sources.ifEmpty { listOf(item) }) {
            if (source.optBoolean("locked")) continue
            val sourceId = source.text("id")
            val key = if (sources.isEmpty()) id else if (validId.matches(sourceId)) "ep_$sourceId" else continue
            val label = source.text("name").ifBlank { source.text("title") }
            val route = sources.isNotEmpty() && routeLabel.matches(label)
            if (route && routeAdded) continue
            val name = if (route) title else label.ifBlank { title }
            if (name.isBlank() || !result.ids.add(key)) continue
            if (route) routeAdded = true
            val artist = source.text("artist").ifBlank { item.text("artist") }.ifBlank { row.text("artist") }
            val collection = !route && sources.size > 1
            val album = if (collection) title else item.text("album").ifBlank { row.text("album") }
            val seconds = if (collection) 0.0 else item.optDouble("durationSeconds",row.optDouble("durationSeconds",0.0))
            result.tracks.add(Entry(key,name,artist,album,api.url("Items/$id/Images/Primary").toString(),
                (source.optDouble("durationSeconds",seconds) * 1000).toLong(),
                false,source.text("container").uppercase(),"Audio",0,
                portalRoutes = if (route) routes else emptyList()))
        }
    }

    private fun JSONObject.music(): Boolean {
        val category = text("category").uppercase()
        val kind = text("itemKind").uppercase()
        return category in setOf("","MUSIC") && kind !in setOf("LIVE_STREAM","RADIO_STREAM","VOD_SERIES","VOD_MOVIE")
    }

    // The count probe itself never expands a sample or starts a crawl.
    // Only a complete, self-contained directory page can establish a song count.
    suspend fun resources(fresh: Boolean = false): ResourceCounts {
        val response = if (fresh) catalog(1) else firstPage()
        val data = response.optJSONArray("items") ?: throw ApiFailure(502,"音乐目录返回格式异常")
        val total = response.optLong("totalCount",-1).takeIf { it >= data.length() }
        val more = response.optBoolean("hasMore",true)
        val summary = ResourceCounts(null,null,total,portal = true)
        if (more || (total != null && total != data.length().toLong())) return summary
        val rows = response.rows("items")
        if (rows.size != data.length()) return summary
        if (total != null && rows.map { it.text("id") }.distinct().size < total) return summary
        val result = Results()
        for (row in rows) {
            if (!row.music() || row.optBoolean("locked")) continue
            val id = row.text("id")
            if (!validId.matches(id) || row.rows("sources").isEmpty()) return summary
            if (result.seen.add(id)) expand(row,result)
        }
        return summary.copy(songs = result.tracks.size.toLong())
    }

    // A scan owns its own cursor. Browsing, resource counts and searches must
    // never reset the pending collections or count a collection as one song.
    suspend fun scan(journal: ScanJournal?, headroom: suspend () -> Unit = {}, emit: suspend (List<Entry>) -> Unit) {
        val result = Results()
        var expected = 0
        var consumed = 0
        // Raw page positions can reach totalCount despite a moving boundary
        // skipping a directory. Include locked and non-music IDs in coverage.
        suspend fun verifyCoverage() {
            if (result.seen.size >= expected) return
            // The missing ID may precede the last checkpoint. Revalidate from
            // page one on explicit retry, leaving any complete index intact.
            journal?.clear("portal")
            throw ApiFailure(Issue("D05","音乐目录数量不符，请重试统计"))
        }
        val previous = journal?.restore("portal").orEmpty()
        if (previous.isNotEmpty()) {
            headroom()
            val response = catalog(previous.size)
            val ids = response.rows("items").map { it.text("id") }
            if (ids == previous.last().ids) {
                for (chunk in previous) {
                    currentCoroutineContext().ensureActive()
                    result.seen.addAll(chunk.ids.filter(validId::matches))
                    chunk.rows.forEach { result.ids.add(it.id) }
                    if (chunk.rows.isNotEmpty()) emit(chunk.rows)
                    result.page++
                    consumed += chunk.ids.size
                    expected = chunk.expected
                }
                expected = maxOf(expected,response.optInt("totalCount",-1))
                if (!response.optBoolean("hasMore",true) && consumed >= expected) return verifyCoverage()
            } else journal?.clear("portal")
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            headroom()
            if (result.page > 10_000) throw ApiFailure(Issue("D05","目录超过一万页，无法确认结束位置"))
            val response = catalog(result.page++)
            val data = response.optJSONArray("items") ?: throw ApiFailure(502,"音乐目录返回格式异常")
            expected = maxOf(expected,response.optInt("totalCount",-1))
            if (data.length() == 0) {
                if (consumed < expected || response.optBoolean("hasMore"))
                    throw ApiFailure(Issue("D05","音乐目录提前结束，无法确认后续歌曲"))
                return verifyCoverage()
            }
            val before = result.seen.size
            val rows = response.rows("items")
            if (rows.size != data.length()) throw ApiFailure(502,"音乐目录返回格式异常")
            val saved = mutableListOf<Entry>()
            val pending = rows.filter { row ->
                val id = row.text("id")
                validId.matches(id) && result.seen.add(id) && row.music() && !row.optBoolean("locked")
            }
            // The list sometimes embeds tracks, sometimes needs one call per
            // collection. Bound concurrent requests and merge in server order.
            for (group in pending.chunked(4)) {
                headroom()
                currentCoroutineContext().ensureActive()
                val items = coroutineScope { group.map { async { detail(it) } }.awaitAll() }
                group.forEachIndexed { index,row -> append(row,items[index],result) }
                if (result.tracks.isNotEmpty()) {
                    saved.addAll(result.tracks)
                    emit(result.tracks.toList())
                    result.tracks.clear()
                }
            }
            if (result.seen.size == before) throw ApiFailure(Issue("D04","服务端重复返回音乐目录"))
            journal?.append("portal",consumed,ScanChunk(rows.map { it.text("id") },saved,expected,60))
            consumed += data.length()
            if (response.has("hasMore") && !response.optBoolean("hasMore",true) && consumed >= expected) return verifyCoverage()
        }
    }

    suspend fun load(query: Query, offset: Int, limit: Int, fresh: Boolean = false): Page = mutex.withLock {
        if (offset == 0 || query !in results) {
            results.remove(query)
            if (results.size >= 4) results.remove(results.keys.first())
            results[query] = Results()
        }
        val r = results.getValue(query)
        var expanded = 0
        while (r.tracks.size < offset + limit) {
            if (expanded >= 4 && r.tracks.size > offset) break
            if (r.pending.isEmpty()) {
                if (!r.more) break
                val response = if (!fresh && query.kind == Kind.RECENT && query.key.isEmpty() &&
                    offset == 0 && r.page == 1) firstPage() else catalog(r.page,query.key)
                val rows = response.rows("items")
                if (!response.has("items") || response.optJSONArray("items") == null)
                    throw ApiFailure(502,"音乐目录返回格式异常")
                val before = r.seen.size
                for (row in rows) {
                    val id = row.text("id")
                    if (!validId.matches(id) || !r.seen.add(id) || !row.music() || row.optBoolean("locked")) continue
                    if (query.kind == Kind.SEARCH && row.text("category").isBlank() && row.text("itemKind") != "MUSIC_AUDIO") continue
                    r.pending.add(row)
                }
                val total = response.optInt("totalCount",-1)
                val advances = r.seen.size > before
                r.more = advances && response.optBoolean("hasMore",
                    if (total >= 0) r.seen.size < total else rows.size == 60)
                r.page++
                if (r.pending.isEmpty()) continue
            }
            expand(r.pending.first,r)
            r.pending.removeFirst()
            expanded++
        }
        val more = r.more || r.pending.isNotEmpty()
        val end = minOf(r.tracks.size,offset + limit)
        val items = r.tracks.subList(minOf(offset,end),end).toList()
        Page(items,r.tracks.size + if (more) 1 else 0,exactTotal = !more)
    }
}

// Resolve only at playback time. Signed gateway URLs must not enter the queue.
internal fun portalStreams(owner: Account, id: String, client: OkHttpClient, calls: WarmCalls? = null): List<HttpUrl> {
    if (!validId.matches(id)) throw IOException("无效曲目标识")
    val root = owner.base.trimEnd('/') + "/"
    val url = root + "emby/Items/$id/PlaybackInfo?WebPortal=1"
    val request = Request.Builder().url(url).header("X-Emby-Token",owner.token)
        .header("X-Emby-Device-Id",owner.device)
        .post("{}".toRequestBody("application/json".toMediaType())).build()
    val call = client.newCall(request)
    (calls?.track(call) ?: call).execute().use { response ->
        if (!response.isSuccessful) throw ApiFailure(response.code,"音乐播放请求失败（HTTP ${response.code}）")
        val body = try { JSONObject(response.body?.string().orEmpty()) }
            catch (e: org.json.JSONException) { throw IOException("音乐播放信息格式异常",e) }
        val guard = PortalGuard(request.url,owner.token)
        val preferred = body.text("PreferredRouteCode")
        val choices = body.rows("MediaSources").filterNot { it.optBoolean("locked") }
        return choices.sortedByDescending { preferred.isNotEmpty() && it.text("XRouteCode") == preferred }
            .mapNotNull { source ->
                val target = source.text("DirectStreamUrl").ifEmpty { source.text("Path") }
                val resolved = if (target.startsWith("/") && !target.startsWith("//")) request.url.resolve(target)
                    else target.toHttpUrlOrNull()
                resolved?.takeIf { it.username.isEmpty() && it.password.isEmpty() && !guard.rejects(it) &&
                    (it.isHttps || (!request.url.isHttps && it.host == request.url.host && it.port == request.url.port)) }
            }.distinct()
    }
}
