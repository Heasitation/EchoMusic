package app.echobay.music

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class ScanBatch(val tag: String, val rows: List<Entry> = emptyList(),
                              val finished: Boolean = false, val problem: String? = null)
internal data class ScanSource(val count: Int = 0, val finished: Boolean = false, val problem: String? = null)

// StartIndex counts raw server items. Short pages and TotalRecordCount are only
// hints. Some Emby providers cap Limit or report the size of just one page.
internal suspend fun scanPages(fetch: suspend (Int,Int) -> Page, emit: suspend (List<Entry>) -> Unit): Boolean {
    var offset = 0
    var expected = 0
    var limit = 400
    var found = false
    val seen = hashSetOf<String>()
    val pages = hashSetOf<List<String>>()
    while (true) {
        currentCoroutineContext().ensureActive()
        val page = try { fetch(offset,limit) } catch (e: ApiFailure) {
            if (limit == 400 && e.status in setOf(400,413,422)) { limit = 50; continue }
            throw e
        }
        if (page.rawCount == 0) {
            if (offset < expected) {
                if (limit > 50) { limit = 50; continue }
                throw ApiFailure(Issue("D05","服务端提前返回空页，已读 $offset 条，接口报告 $expected 条"))
            }
            return found
        }
        val ids = page.filteredIds ?: page.items.map { it.id }
        if (!pages.add(ids)) {
            if (limit > 50) { limit = 50; continue }
            throw ApiFailure(Issue("D04","服务端重复返回同一页，无法确认后续歌曲"))
        }
        val new = page.items.filter { seen.add(it.id) }
        if (new.isNotEmpty()) {
            found = true
            emit(new)
        }
        expected = maxOf(expected,page.reportedTotal ?: 0)
        offset += page.rawCount
    }
}

// A failed or slow provider must not stop pagination of the other libraries.
internal fun Emby.scanLibrary(deep: Boolean): Flow<ScanBatch> = channelFlow {
    val permits = Semaphore(3)
    for (source in leaves) launch {
        permits.withPermit {
            val seen = hashSetOf<String>()
            suspend fun publish(batch: List<Entry>) {
                val fresh = batch.filter { seen.add(it.id) }
                if (fresh.isNotEmpty()) send(ScanBatch(source.tag,
                    if (sources.isEmpty()) fresh else fresh.map(source::scoped)))
            }
            val problem = try {
                if (source.account.portalMusic) source.portal.scan(::publish)
                else if (source.local == null) source.catalog.scan(deep,::publish)
                else {
                    if (deep) source.local.invalidate()
                    var offset = 0
                    do {
                        val page = source.local.load(Query(Kind.ALL),offset,400)
                        publish(page.items)
                        offset += page.items.size
                    } while (page.items.isNotEmpty() && offset < page.total)
                }
                null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.userMessage() }
            send(ScanBatch(source.tag,finished = true,problem = problem))
        }
    }
}.flowOn(Dispatchers.Default)
