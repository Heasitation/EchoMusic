package app.echobay.music

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

enum class SourceMode { SERVER, ALL, PHONE }

internal const val MIX = "echobay://all"
internal const val PHONE = "echobay://phone"
internal const val ROUTE = "_echobaySource"
internal val Account.mode get() = when (base) {
    MIX -> SourceMode.ALL
    PHONE -> SourceMode.PHONE
    else -> SourceMode.SERVER
}

internal fun localSource(app: TideApp) =
    Emby(Account(PHONE, "本地音乐", "device", "", app.device), local = PhoneLibrary(app))

internal fun combine(sources: List<Emby>): Emby {
    require(sources.isNotEmpty())
    val id = UUID.nameUUIDFromBytes(sources.joinToString("\n") { it.account.keyId }.toByteArray())
    return Emby(Account(MIX, "全部来源", id.toString(), "", ""), sources = sources).apply {
        applyLabels(Profiles(sources.map { it.account }))
    }
}

// Only the aggregate uses namespaced IDs. Never send them to a provider.
internal fun Emby.origin(id: String): Emby = if (sources.isEmpty()) this
    else routes[id.substringBefore(':')] ?: throw ApiFailure(Issue("S01","来源已移除，请刷新音乐库"))
internal fun Emby.raw(id: String) = if (sources.isEmpty()) id else id.substringAfter(':')
internal fun Emby.mark(url: HttpUrl) = url.newBuilder().setQueryParameter(ROUTE, tag).build().toString()
internal fun Emby.provider(tag: String) = if (sources.isEmpty()) takeIf { it.tag == tag } else routes[tag]
internal fun Emby.coverUrl(url: String): String {
    if (local != null || sources.isNotEmpty()) return url
    val http = url.toHttpUrlOrNull() ?: return url
    return if (http.queryParameter(ROUTE) == null) mark(http) else url
}
internal fun Emby.scoped(row: Entry) = row.copy(
    id = "$tag:${row.id}",
    albumId = row.albumId.takeIf(String::isNotEmpty)?.let { "$tag:$it" }.orEmpty(),
    artwork = row.artwork?.let { if (local != null) it else mark(it.toHttpUrl()) }
)

internal fun Emby.label(id: String): String {
    if (sources.isEmpty()) return if (local != null) account.name else account.shortName
    return sourceLabels[id.substringBefore(':')].orEmpty()
}

internal fun Emby.authFor(url: HttpUrl): Account? {
    if (local != null) return null
    val tag = url.queryParameter(ROUTE)
    if (tag != null) return provider(tag)?.takeIf { it.local == null }?.account
    if (sources.isEmpty()) return account.takeUnless {
        val user = url.queryParameter("UserId")
        user != null && user != it.user
    }
    // HLS relative segments may omit the master's query parameters.
    url.queryParameter("PlaySessionId")?.let { session ->
        hlsOwners[session]?.let { owner -> return sources.firstOrNull { it.account.keyId == owner.keyId }?.account }
    }
    val user = url.queryParameter("UserId")
    return sources.singleOrNull { it.local == null &&
        (url.toString().startsWith(it.account.base + "/emby/") || url.toString().startsWith(it.account.endpoint + "/emby/")) &&
        (user == null || user == it.account.user) }?.account
}

data class SourceOffset(val next: Int, val total: Int, val error: String? = null)

internal suspend fun Emby.merged(query: Query, offset: Int, limit: Int,
                                 cursor: Map<String,SourceOffset>?, retryFailed: Boolean = false): Page = coroutineScope {
    if (query.kind in listOf(Kind.ALBUM, Kind.ARTIST, Kind.PLAYLIST)) {
        val src = origin(query.key)
        val page = src.load(query.copy(key = raw(query.key)), offset, limit)
        return@coroutineScope page.copy(items = page.items.map(src::scoped))
    }
    val pending = sources.filter { src ->
        val state = cursor?.get(src.tag)
        if (retryFailed) state?.error != null else state == null || state.next < state.total
    }
    val size = (limit + pending.size - 1) / pending.size.coerceAtLeast(1)
    val next = cursor.orEmpty().toMutableMap()
    val batches = pending.map { src ->
        async {
            val start = cursor?.get(src.tag)?.next ?: 0
            try {
                val page = browseSlots.withPermit { src.load(query, start, size) }
                val end = start + page.items.size
                val count = if (page.items.isEmpty()) end else maxOf(end, page.total)
                Triple(src.tag, SourceOffset(end, count), page.items.map(src::scoped))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val problem = e.issue()
                val reason = if (problem.code == "N02") "连接或读取超时，请换线路或稍后重试" else problem.hint
                Triple(src.tag, SourceOffset(start,start,"${label(src.tag)}（${problem.code}）$reason"), emptyList())
            }
        }
    }.awaitAll()
    batches.forEach { (tag, state, _) -> next[tag] = state }
    val errors = next.values.mapNotNull { it.error }
    if (errors.size == sources.size) throw ApiFailure(Issue("S02","全部来源暂不可用 · " + errors.joinToString("、")))
    val rows = buildList {
        for (i in 0 until (batches.maxOfOrNull { it.third.size } ?: 0))
            batches.forEach { (_, _, items) -> items.getOrNull(i)?.let { add(it) } }
    }
    Page(rows, next.values.sumOf { it.total },
        if (errors.isEmpty()) null else errors.joinToString("\n"),
        errors.isEmpty(), next)
}
