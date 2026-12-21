package app.echobay.music

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class LibraryScanTest {
    private fun provider(server: MockWebServer, user: String = "u") =
        Emby(Account(server.url("/").toString(),user,user,"session","device"))
    private fun song(id: String) = """{"Id":"$id","Name":"Track $id","Type":"Audio"}"""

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
}
