package app.echobay.music

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class LibraryScanTest {
    private fun provider(server: MockWebServer, user: String = "u") =
        Emby(Account(server.url("/").toString(),user,user,"session","device"))
    private fun song(id: String) = """{"Id":"$id","Name":"Track $id","Type":"Audio"}"""

    @Test fun scanDoesNotRequestPagesWhilePlaybackNeedsBandwidth() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            web.enqueue(MockResponse().setBody("""{"Items":[${song("31")}],"TotalRecordCount":1}"""))
            web.enqueue(MockResponse().setBody("""{"Items":[]}"""))
            val waiting = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            val scan = async {
                provider(web).scanLibrary(false,headroom = {
                    waiting.complete(Unit)
                    ready.await()
                }).toList()
            }
            withTimeout(3000) { waiting.await() }
            assertEquals(0,web.requestCount)
            ready.complete(Unit)
            assertEquals("31",withTimeout(5000) { scan.await() }.flatMap { it.rows }.single().id)
        }
    }

    @Test fun twentyThousandWithCappedPagesAndUnreliableTotals() = runBlocking {
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val start = url.queryParameter("StartIndex")!!.toInt()
                    val rows = (start until minOf(20000,start+137)).joinToString { song(it.toString()) }
                    val total = if (start == 0) "" else ""","TotalRecordCount":137"""
                    return MockResponse().setBody("""{"Items":[$rows]$total}""")
                }
            }
            web.start()
            val batches = provider(web).scanLibrary(false).toList()
            assertNull(batches.last().problem)
            val rows = batches.flatMap { it.rows }
            assertEquals(20000,rows.size)
            assertEquals("19999",rows.last().id)
            assertEquals(20000,rows.distinctBy { it.id }.size)
        }
    }

    @Test fun rawOffsetsSkipMixedAndFullyFilteredPagesAndScanMusicViews() = runBlocking {
        MockWebServer().use { web ->
            val movie = """{"Id":"v","Type":"Movie","MediaType":"Video"}"""
            val folder = """{"Id":"f","IsFolder":true}"""
            val starts = mutableListOf<Int>()
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    if (url.encodedPath.endsWith("/Views")) return MockResponse().setBody(
                        """{"Items":[{"Id":"videos","CollectionType":"movies"},{"Id":"extra","CollectionType":"music"}]}""")
                    val start = url.queryParameter("StartIndex")!!.toInt()
                    val parent = url.queryParameter("ParentId")
                    val rows = when (parent) {
                        null -> {
                            starts.add(start)
                            when (start) {
                                0 -> song("1") + "," + movie
                                2 -> folder
                                3 -> song("2") + "," + song("1")
                                else -> ""
                            }
                        }
                        "extra" -> if (start == 0) song("2") + "," + song("3") else ""
                        else -> return MockResponse().setResponseCode(418)
                    }
                    return MockResponse().setBody("""{"Items":[$rows]}""")
                }
            }
            web.start()
            val events = provider(web).scanLibrary(true).toList()
            assertNull(events.last().problem)
            assertEquals(listOf(0,2,3,5),starts)
            assertEquals(listOf("1","2","3"),events.flatMap { it.rows }.map { it.id })
        }
    }

    @Test fun parentOnlyCatalogCanRecoverFromMissingRootRoute() = runBlocking {
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    if (url.encodedPath.endsWith("/Views"))
                        return MockResponse().setBody("""{"Items":[{"Id":"p","CollectionType":"music"}]}""")
                    if (url.queryParameter("ParentId") == null) return MockResponse().setResponseCode(404)
                    val items = if (url.queryParameter("StartIndex") == "0") song("track") else ""
                    return MockResponse().setBody("""{"Items":[$items]}""")
                }
            }
            web.start()
            val events = provider(web).scanLibrary(false).toList()
            assertNull(events.last().problem)
            assertEquals("track",events.flatMap { it.rows }.single().id)
        }
    }

    @Test fun repeatAndPrematureEmptyDoNotHideOtherProvidersOrCountAsSuccess() = runBlocking {
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val start = url.queryParameter("StartIndex")!!.toInt()
                    val user = url.pathSegments[2]
                    val rows = when {
                        user == "stuck" || start == 0 -> song("1")
                        user == "ok" && start == 1 -> song("2")
                        else -> ""
                    }
                    return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":2}""")
                }
            }
            web.start()
            val sources = listOf("stuck","short","ok").map { provider(web,it) }
            val events = combine(sources).scanLibrary(false).toList()
            val done = events.filter { it.finished }.associateBy { it.tag }
            assertEquals(3,done.size)
            assertTrue(done.getValue(sources[0].tag).problem!!.startsWith("D04"))
            assertTrue(done.getValue(sources[1].tag).problem!!.startsWith("D05"))
            assertNull(done.getValue(sources[2].tag).problem)
            assertEquals(4,events.flatMap { it.rows }.distinctBy { it.id }.size)
            assertTrue(web.requestCount < 12)
        }
    }

    @Test fun boundedWindowConsumesPagesInOrderAndRecoversFromChangedCap() = runBlocking {
        val window = kotlinx.coroutines.CompletableDeferred<Unit>()
        val requests = mutableListOf<Int>()
        val output = mutableListOf<String>()
        scanPages({ start,limit ->
            requests.add(start)
            if (start == 1200) window.complete(Unit)
            if (start == 400) kotlinx.coroutines.withTimeout(3000) { window.await() }
            val end = minOf(1601,start + if (start >= 400) 173 else limit)
            val entries = (start until end).map { Entry(it.toString(),"S","","",null,0,false,"","Audio",0) }
            Page(entries,1601,reportedTotal = 1601)
        }) { rows -> output.addAll(rows.map { it.id }) }
        assertEquals(listOf(0,400,800,1200),requests.take(4))
        assertEquals((0..1600).map(Int::toString),output)
        assertTrue(573 in requests)
    }

    @Test fun portalDetailsOverlapWithoutReorderingOrDuplicatingSongs() = runBlocking {
        MockWebServer().use { web ->
            val started = java.util.concurrent.CountDownLatch(4)
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.requestUrl!!.pathSegments.last()
                    if (id == "media") return MockResponse().setBody(
                        """{"items":[{"id":1},{"id":2},{"id":3},{"id":4},{"id":4}],"hasMore":false}""")
                    started.countDown()
                    if (!started.await(5,java.util.concurrent.TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody("""{"item":{"id":$id,"sources":[{"id":$id,"name":"song $id"}]}}""")
                }
            }
            web.start()
            val api = Emby(provider(web).account.copy(usePortal = true))
            val batches = api.scanLibrary(true).toList()
            assertNull(batches.last().problem)
            assertEquals(listOf("ep_1","ep_2","ep_3","ep_4"),batches.flatMap { it.rows }.map { it.id })
            assertEquals(5,web.requestCount)
        }
    }
}
