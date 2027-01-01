package app.echobay.music

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Keep the standard Emby query fast. Negotiate a different route only on the
// first page. Only try search-specific routes after browsing returned no tracks.
internal class MusicCatalog(private val api: Emby) {
    private val gate = Mutex()
    private val userPath = "Users/${api.account.user}/Items"
    private data class Route(val shared: Boolean, val mediaFilter: Boolean, val parents: List<String> = emptyList())
    @Volatile private var selected: Route? = null
    private val primary = Route(false,false)
    private val alternatives = listOf(Route(true,false), Route(false,true), Route(true,true))
    @Volatile private var browseEmpty = false
    @Volatile private var searchRoute: Route? = null

    val hasSearchResults get() = searchRoute != null

    private suspend fun query(route: Route, p: Map<String,String>, offset: Int, limit: Int): Page {
        val args = p.toMutableMap()
        if (route.mediaFilter) {
            args.remove("IncludeItemTypes")
            args["MediaTypes"] = "Audio"
        }
        if (route != primary) args.keys.removeAll(listOf("Fields", "ImageTypeLimit", "EnableImages"))
        if (route != primary && args["SortBy"] == "DateCreated,SortName") args["SortBy"] = "DateCreated"
        val path = if (route.shared) {
            args["UserId"] = api.account.user
            "Items"
        } else userPath
        if (route.parents.isEmpty() || args.containsKey("ParentId"))
            return api.readPage(path, args, offset, limit, songsOnly = true)

        // Treat views as consecutive ranges, keeping the page boundary stable
        // when an account has more than one music library.
        val rows = mutableListOf<Entry>()
        var total = 0
        var exact = true
        var failure: Exception? = null
        for (parent in route.parents) {
            val start = (offset - total).coerceAtLeast(0)
            val size = (limit - rows.size).coerceAtLeast(1)
            val params = args + mapOf("ParentId" to parent, "StartIndex" to start.toString(), "Limit" to size.toString())
            val page = try {
                api.readPage(path, params, start, size, songsOnly = true)
            } catch (e: ApiFailure) {
                if (e.status !in setOf(403,404)) throw e
                failure = e
                exact = false
                continue
            }
            rows.addAll(page.items.take(limit - rows.size))
            total += page.total
            exact = exact && page.exactTotal
            if (!page.exactTotal && page.items.size >= size && rows.size >= limit) break
        }
        if (failure != null && rows.isEmpty()) throw failure
        return Page(rows, total, exactTotal = exact)
    }

    // Pin each route and parent for the duration of its scan. Background
    // queries can renegotiate the default route independently.
    suspend fun scan(deep: Boolean, journal: ScanJournal?, headroom: suspend () -> Unit = {}, emit: suspend (List<Entry>) -> Unit) {
        val routes = (listOfNotNull(selected?.copy(parents = emptyList()),primary) + alternatives).distinct()
        suspend fun walk(parent: String?): Boolean {
            var supported = false
            var last: Exception? = null
            for (route in routes) {
                var started = false
                val found = try {
                    scanPages({ offset, limit ->
                        headroom()
                        val args = api.songArgs(offset,limit)
                        if (offset > 0) args["EnableTotalRecordCount"] = "false"
                        if (parent != null) args["ParentId"] = parent
                        query(route,args,offset,limit).also { started = true }
                    },journal,"emby:${route.shared}:${route.mediaFilter}:${parent.orEmpty()}",emit)
                } catch (e: ApiFailure) {
                    if (started || e.status !in setOf(400,404,405,422,501) && !(supported && route.shared && e.status == 403)) throw e
                    last = e
                    continue
                } catch (e: org.json.JSONException) {
                    if (started) throw e
                    last = e
                    continue
                }
                supported = true
                if (found) return true
            }
            if (!supported) throw last ?: ApiFailure(Issue("D03","未提供音乐列表"))
            return false
        }
        var rootFailure: ApiFailure? = null
        val rootFound = try { walk(null) } catch (e: ApiFailure) {
            // Some accounts expose songs only through ParentId. On a manual
            // scan also try those libraries after a broken root page.
            if (e.status !in setOf(400,404,405,422,501) && !(deep && e.issue.code in setOf("D04","D05"))) throw e
            rootFailure = e
            false
        }
        browseEmpty = !rootFound
        if (!deep && rootFound) return
        val views = try { api.request("Users/${api.account.user}/Views").getJSONArray("Items") }
        catch (e: ApiFailure) {
            if (rootFound && e.status in setOf(404,405,501)) return
            throw e
        }
        val parents = (0 until views.length()).mapNotNull { i ->
            val view = views.optJSONObject(i) ?: return@mapNotNull null
            val type = if (view.isNull("CollectionType")) "" else view.optString("CollectionType").lowercase()
            if (type != "music" && (rootFound || type !in setOf("mixed","folders",""))) return@mapNotNull null
            view.optString("Id").takeIf { it.isNotBlank() && it != "null" }
        }.distinct()
        var problem: Exception? = null
        var parentFound = false
        for (parent in parents) {
            try { if (walk(parent)) parentFound = true }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is ApiFailure && e.status in setOf(401,429)) throw e
                problem = e
            }
        }
        if (parentFound) browseEmpty = false
        problem?.let { throw it }
        rootFailure?.let { if (!parentFound || it.issue.code in setOf("D04","D05")) throw it }
    }

    suspend fun load(kind: Kind, args: Map<String,String>, offset: Int, limit: Int): Page {
        val root = kind == Kind.RECENT || kind == Kind.ALL
        // Only explicit searches can discover search-only catalogs. Keep their
        // route separate so a keyword hit never becomes a browse total.
        val search = kind == Kind.SEARCH && browseEmpty && args["SearchTerm"].orEmpty().isNotBlank()
        if (search) searchRoute?.let { return query(it,args,offset,limit) }
        if ((!root && !search) || offset > 0) return query(selected ?: primary, args, offset, limit)
        return gate.withLock {
            var unavailable: Exception? = null
            var empty: Page? = null
            suspend fun attempt(route: Route): Page? {
                val result = try { query(route,args,offset,limit) }
                catch (e: org.json.JSONException) {
                    unavailable = e
                    return null
                }
                catch (e: ApiFailure) {
                    if (e.status !in setOf(400,404,405,422,501) && !(route.shared && e.status == 403 && empty != null)) throw e
                    unavailable = e
                    return null
                }
                if (result.items.isNotEmpty()) {
                    if (search) searchRoute = route else {
                        browseEmpty = false
                        selected = route
                    }
                    return result
                }
                if (empty == null) empty = result
                return null
            }
            val previous = if (search) searchRoute else selected
            val routes = (listOfNotNull(previous, primary) + alternatives).distinct()
            for (route in routes) attempt(route)?.let { return@withLock it }
            if (search) return@withLock empty ?: throw unavailable ?: ApiFailure(404, "服务商未提供歌曲搜索接口")
            val views = try { api.request("Users/${api.account.user}/Views").getJSONArray("Items") }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is ApiFailure && e.status in listOf(401,403,429)) throw e
                if (empty != null) browseEmpty = true
                return@withLock (empty ?: throw (unavailable ?: e)).copy(
                    notice = "${e.issue().code} · 全库没有返回单曲，暂时无法读取此账号的媒体库列表。", probeError = e.userMessage())
            }
            var music = 0
            val parents = (0 until views.length()).mapNotNull { i ->
                val view = views.optJSONObject(i) ?: return@mapNotNull null
                val type = if (view.isNull("CollectionType")) "" else view.optString("CollectionType").lowercase()
                if (type == "music") music++
                if (type !in setOf("music","mixed","folders","")) return@mapNotNull null
                view.optString("Id").takeIf { it.isNotBlank() && it != "null" }
            }.distinct()
            if (parents.isNotEmpty()) {
                for (route in (listOf(primary) + alternatives).map { it.copy(parents = parents) }) {
                    if (route != previous) attempt(route)?.let { return@withLock it }
                }
            }
            if (empty == null) throw unavailable ?: ApiFailure(Issue("D03","服务商未提供歌曲列表接口"))
            selected = null
            browseEmpty = true
            val notice = when {
                music > 0 -> "账号可见 ${music} 个音乐库，但服务商没有返回可播放的单曲。"
                views.length() == 0 -> "此账号没有可见的音乐库，请向服务商确认账号权限。"
                else -> "此账号未发现独立音乐库或单曲，请向服务商确认是否开放音乐。"
            }
            empty!!.copy(notice = notice + " 也可以直接搜索歌名或歌手。")
        }
    }
}

internal data class ResourceCounts(val songs: Long?, val albums: Long?,
                                   val directory: Long? = null, val portal: Boolean = false,
                                   val scannedSongs: Int? = null, val previousSongs: Long? = null) {
    private fun format(value: Long?) = value?.let { "%,d".format(java.util.Locale.US,it) } ?: "未统计"

    fun musicTotals(): List<Pair<String,String>> {
        val tracks = when {
            songs != null -> "歌曲" to format(songs)
            scannedSongs != null -> "上次扫描" to (format(scannedSongs.toLong()) + " 首")
            previousSongs != null -> "上次统计" to (format(previousSongs) + " 首")
            else -> "歌曲" to "未统计"
        }
        return listOf(tracks, if (portal) "音乐目录" to format(directory) else "专辑" to format(albums))
    }
}

internal suspend fun Emby.resources(onProblem: (Kind,String) -> Unit = { _,_ -> }): ResourceCounts {
    if (local == null && sources.isEmpty() && account.portalMusic) return portal.resources()
    // Global Counts can describe the entire video library. Only accept totals
    // attached to a nonempty, type-checked first page visible to this account.
    suspend fun count(kind: Kind, songsKnown: Boolean = false): Long? = try {
        val page = load(Query(kind), limit = 8)
        when {
            page.items.isEmpty() && kind == Kind.ALL && hasSearchResults -> {
                onProblem(kind,"仅可搜索歌曲，无法确认全库数量")
                null
            }
            page.probeError != null -> {
                onProblem(kind,page.probeError)
                null
            }
            page.items.isEmpty() -> 0L
            page.exactTotal -> page.total.toLong()
            else -> null
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        // A rate-limited album probe need not discard a verified song count.
        // With unknown songs, abort to avoid scheduling a scan against the limit.
        if (e is ApiFailure && (e.status == 401 || e.status == 429 && !songsKnown)) throw e
        onProblem(kind,e.userMessage())
        null
    }
    val songs = count(Kind.ALL)
    return ResourceCounts(songs, count(Kind.ALBUMS, songsKnown = songs != null))
}
