package app.echobay.music

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class ScanBatch(val tag: String, val rows: List<Entry> = emptyList(),
                              val finished: Boolean = false, val problem: String? = null,
                              val savedAt: Long = 0, val pending: Boolean = false, val saveFailed: Boolean = false)
internal data class ScanSource(val count: Int = 0, val finished: Boolean = false, val problem: String? = null,
                               val savedAt: Long = 0, val pending: Boolean = false)

// StartIndex counts raw server items. Short pages and TotalRecordCount are only
// hints. Some Emby providers cap Limit or report the size of just one page.
internal suspend fun scanPages(fetch: suspend (Int,Int) -> Page, journal: ScanJournal? = null,
                               scope: String = "root", emit: suspend (List<Entry>) -> Unit): Boolean {
    return supervisorScope {
        val pending = mutableMapOf<Int,Deferred<Page>>()
        fun clearWindow() {
            pending.values.forEach { it.cancel() }
            pending.clear()
        }
        var stride = 0
        var offset = 0
        var expected = 0
        var limit = 400
        var found = false
        val seen = hashSetOf<String>()
        val pages = hashSetOf<List<String>>()
        val previous = journal?.restore(scope).orEmpty()
        if (previous.isNotEmpty()) {
            // Validate the last committed page before trusting a remote offset.
            val last = previous.last()
            val start = previous.sumOf { it.ids.size } - last.ids.size
            val check = fetch(start,last.limit)
            if ((check.filteredIds ?: check.items.map { it.id }) == last.ids) {
                for (chunk in previous) {
                    currentCoroutineContext().ensureActive()
                    pages.add(chunk.ids)
                    offset += chunk.ids.size
                    stride = chunk.ids.size
                    expected = chunk.expected
                    limit = chunk.limit
                    if (chunk.rows.isNotEmpty()) {
                        found = true
                        chunk.rows.forEach { seen.add(it.id) }
                        emit(chunk.rows)
                    }
                }
            } else journal?.clear(scope)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = try { pending.remove(offset)?.await() ?: fetch(offset,limit) } catch (e: ApiFailure) {
                if (limit == 400 && e.status in setOf(400,413,422)) { clearWindow(); limit = 50; continue }
                throw e
            }
            if (page.rawCount == 0) {
                if (offset < expected) {
                    if (limit > 50) { clearWindow(); limit = 50; continue }
                    throw ApiFailure(Issue("D05","服务端提前返回空页，已读 $offset 条，接口报告 $expected 条"))
                }
                break
            }
            val ids = page.filteredIds ?: page.items.map { it.id }
            if (!pages.add(ids)) {
                if (limit > 50) { clearWindow(); limit = 50; continue }
                throw ApiFailure(Issue("D04","服务端重复返回同一页，无法确认后续歌曲"))
            }
            // Only speculate inside the reported range, after a full page or
            // two consistent capped pages. The actual raw length always wins.
            expected = maxOf(expected,page.reportedTotal ?: 0)
            offset += page.rawCount
            if (stride != page.rawCount) clearWindow()
            if (page.rawCount == limit || page.rawCount == stride) {
                val size = limit
                for (i in 0..2) {
                    val next = offset + i * page.rawCount
                    if (next >= expected) break
                    pending.getOrPut(next) { async { fetch(next,size) } }
                }
            }
            stride = page.rawCount
            val new = page.items.filter { seen.add(it.id) }
            journal?.append(scope,offset-page.rawCount,ScanChunk(ids,new,expected,limit))
            if (new.isNotEmpty()) {
                found = true
                emit(new)
            }
        }
        clearWindow()
        found
    }
}

// A failed or slow provider must not stop pagination of the other libraries.
internal fun Emby.scanLibrary(deep: Boolean, cache: LibraryCache? = null,
                              refresh: Set<String> = emptySet(), restart: Boolean = false,
                              headroom: suspend () -> Unit = {}): Flow<ScanBatch> = channelFlow {
    cache?.migrateMixed(this@scanLibrary)
    val permits = Semaphore(3)
    for (source in leaves) launch {
        permits.withPermit {
            val owner = source.libraryCacheKey
            val store = cache?.takeIf { source.local == null }
            val journal = store?.journal(owner)
            val seen = hashSetOf<String>()
            val songs = ArrayList<Entry>()
            fun display(rows: List<Entry>) = if (sources.isEmpty()) rows else rows.map(source::scoped)
            suspend fun publish(batch: List<Entry>) {
                val fresh = batch.filter { seen.add(it.id) }
                if (store != null) songs.addAll(fresh)
                if (fresh.isNotEmpty()) send(ScanBatch(source.tag,display(fresh)))
            }
            if (source.tag !in refresh && store != null) {
                val cached = store.readIndex(owner)
                if (cached != null) {
                    send(ScanBatch(source.tag,display(cached),finished = true,
                        savedAt = store.indexTime(owner),pending = journal?.pending() == true))
                    return@withPermit
                }
            }
            if (restart) journal?.clear()
            val problem = try {
                if (source.account.portalMusic) source.portal.scan(journal,headroom,::publish)
                else if (source.local == null) source.catalog.scan(journal?.includeViews(deep) ?: deep,journal,headroom,::publish)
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
            val saved = problem == null && store?.writeIndex(owner,songs) == true
            if (saved) journal?.clear()
            send(ScanBatch(source.tag,finished = true,problem = problem,
                savedAt = if (saved) store!!.indexTime(owner) else 0,
                pending = journal?.pending() == true,
                saveFailed = problem == null && store != null && !saved))
        }
    }
}.flowOn(Dispatchers.Default)
