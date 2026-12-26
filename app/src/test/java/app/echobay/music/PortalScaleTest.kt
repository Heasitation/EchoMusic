package app.echobay.music

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.single
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.toList
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PortalScaleTest {
    private fun row(id: Int) =
        """{"id":$id,"category":"MUSIC","sources":[{"id":${2*id},"name":"Track A$id"},{"id":${2*id+1},"name":"Track B$id"}]}"""

    @Test fun partialPageOverlapCannotPublishAnIncompleteIndex() = runBlocking {
        val folder = Files.createTempDirectory("cc-overlap").toFile()
        try {
            val store = LibraryCache(folder) { SecretKeySpec(ByteArray(32),"AES") }
            MockWebServer().use { web ->
                val server = Emby(Account(web.url("/").toString(),"demo","u","test","phone",usePortal = true))
                fun page(a: Int,b: Int,more: Boolean) = web.enqueue(MockResponse().setBody(
                    """{"items":[${row(a)},${row(b)}],"totalCount":4,"hasMore":$more}"""))
                page(1,2,true)
                page(2,4,false)

                val end = server.scanLibrary(false,store).toList().last()
                assertNotNull("Four slots but only three distinct directories",end.problem)
                assertNull(store.readIndex(server.libraryCacheKey))
                assertFalse(store.journal(server.libraryCacheKey).pending())
                page(1,2,true)
                page(3,4,false)
                val repaired = server.scanLibrary(false,store).toList()
                assertNull(repaired.last().problem)
                assertEquals(8,store.readIndex(server.libraryCacheKey)?.size)
                assertEquals(4,web.requestCount)
            }
        } finally { folder.deleteRecursively() }
    }

    // A synthetic interceptor avoids both external traffic and retaining thousands
    // of RecordedRequests. Every 60th collection requires a separate detail read.
    @Test fun largeCatalogResumesAfterCancellationRateLimitAndTimeout() = runBlocking {
        val dir = Files.createTempDirectory("cc-scale").toFile()
        try {
            val catalogs = java.util.concurrent.atomic.AtomicInteger()
            val details = java.util.concurrent.atomic.AtomicInteger()
            val faults = mutableSetOf(101,151)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val page = request.url.queryParameter("page")?.toInt()
                var status = 200
                val json = if (page == null) {
                    details.incrementAndGet()
                    """{"item":${row(request.url.pathSegments.last().toInt())}}"""
                } else {
                    catalogs.incrementAndGet()
                    check(page in 1..199 && request.url.queryParameter("limit") == "60")
                    if (faults.remove(page)) {
                        if (page == 151) throw java.net.SocketTimeoutException()
                        status = 429
                        "{}"
                    } else {
                        val last = page * 60
                        val rows = (last-59..last).joinToString(",") {
                            if (it == last) """{"id":$it}""" else row(it)
                        }
                        """{"items":[$rows],"totalCount":11940,"hasMore":${page < 199}}"""
                    }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                    .message("fixture").body(json.toResponseBody()).build()
            }.build()
            val account = Account("https://fixture.invalid","demo","u","test","phone",usePortal = true)
            fun api() = Emby(account,client)
            fun store() = LibraryCache(dir) { SecretKeySpec(ByteArray(32),"AES") }
            val owner = api().libraryCacheKey
            val paused = CompletableDeferred<Unit>()
            val first = launch {
                var gates = 0
                api().scanLibrary(false,store(),headroom = {
                    // One page and fifteen groups of four per committed page.
                    if (++gates == 50*16+1) {
                        paused.complete(Unit)
                        awaitCancellation()
                    }
                }).collect()
            }
            withTimeout(60000) { paused.await() }
            first.cancelAndJoin()
            assertEquals(50,catalogs.get())
            assertEquals(50,details.get())
            assertTrue(store().journal(owner).pending())
            var peakBatch = 0
            suspend fun scan(expected: Int, issue: String?) {
                var count = 0
                var terminal = false
                api().scanLibrary(false,store(),setOf(api().tag)).collect { batch ->
                    count += batch.rows.size
                    peakBatch = maxOf(peakBatch,batch.rows.size)
                    if (batch.finished) {
                        terminal = true
                        if (issue == null) assertNull(batch.problem)
                        else assertTrue(batch.problem.orEmpty().contains(issue))
                        assertEquals(issue != null,batch.pending)
                        assertFalse(batch.saveFailed)
                    }
                }
                assertTrue(terminal)
                assertEquals(expected,count)
            }
            scan(12000,"429")
            assertNull(store().readIndex(owner))
            scan(18000,"N02")
            assertNull(store().readIndex(owner))
            scan(23880,null)
            assertEquals(120,peakBatch)
            assertEquals(204,catalogs.get()) // 199 pages + 3 boundary checks + 2 failed reads
            assertEquals(199,details.get())
            val cached = api().scanLibrary(false,store()).single()
            assertTrue(cached.finished && !cached.pending)
            assertEquals(23880,cached.rows.size)
            assertTrue(cached.rows.withIndex().all { (i,item) -> item.id == "ep_${i+2}" })
            assertEquals(403,catalogs.get()+details.get())
            println("CC fixture: largest scan batch=$peakBatch, encrypted index bytes=" +
                dir.walk().filter { it.isFile }.sumOf { it.length() })
        } finally { dir.deleteRecursively() }
    }
}
