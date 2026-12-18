package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

class CatalogTest {
    private val server = MockWebServer()
    private lateinit var api: Emby
    private val empty = """{"Items":[],"TotalRecordCount":0}"""
    @Before fun setup() {
        server.start()
        api = Emby(Account(server.url("/library").toString(),"name","u1","local-auth","device"))
    }
    @After fun stop() { server.shutdown() }
    private fun serve(block: (okhttp3.HttpUrl) -> String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(block(request.requestUrl!!))
        }
    }

    @Test fun twoScopedLibraries() = runBlocking {
        serve { url ->
            val id = url.queryParameter("ParentId")
            when {
                url.encodedPath.endsWith("/Views") -> """{"Items":[{"CollectionType":"movies","Id":"v"},{"CollectionType":"music","Id":"m1"},{"CollectionType":"music","Id":"m2"}]}"""
                id == "m1" || id == "m2" -> {
                    val offset = url.queryParameter("StartIndex")!!.toInt()
                    val limit = url.queryParameter("Limit")!!.toInt()
                    val songs = (offset until minOf(3,offset+limit)).joinToString(",") {
                        """{"Id":"$id-$it","Name":"Track","Type":"Audio"}"""
                    }
                    """{"Items":[$songs],"TotalRecordCount":3}"""
                }
                else -> empty
            }
        }
        val first = api.load(Query(Kind.RECENT),limit = 4)
        assertEquals(6,first.total)
        assertEquals(listOf("m1-0","m1-1","m1-2","m2-0"),first.items.map { it.id })
        val next = api.load(Query(Kind.RECENT),offset = 4,limit = 4)
        assertEquals(listOf("m2-1","m2-2"),next.items.map { it.id })
        val all = api.load(Query(Kind.ALL))
        assertEquals(6,all.items.size)
        repeat(server.requestCount) {
            val req = server.takeRequest()
            assertEquals("local-auth",req.getHeader("X-Emby-Token"))
            assertNotEquals("v",req.requestUrl?.queryParameter("ParentId"))
        }
    }

    @Test fun filmOnlyNeverBecomesMusic() = runBlocking {
        serve {
            when {
                it.encodedPath.endsWith("/Views") -> """{"Items":[{"Id":"1","CollectionType":"movies"},{"Id":"2","CollectionType":"tvshows"}]}"""
                it.encodedPath.endsWith("/Counts") -> """{"SongCount":0,"AlbumCount":0,"ArtistCount":0,"MovieCount":401,"SeriesCount":29}"""
                else -> """{"Items":[{"Id":"wrong","Type":"Movie","MediaType":"Video"}],"TotalRecordCount":1}"""
            }
        }
        val page = api.load(Query(Kind.ALL))
        assertTrue(page.items.isEmpty())
        assertTrue(page.notice.orEmpty().contains("未发现独立音乐库"))
        val stats = api.resources()
        assertEquals(listOf("0","0","0"),stats.musicTotals().map { it.second })
        assertEquals(3,stats.musicTotals().size)
    }

    @Test fun otherEndpointCarriesUserAndSearch() = runBlocking {
        serve {
            if (it.encodedPath == "/library/emby/Items" && it.queryParameter("UserId") == "u1")
                """{"Items":[{"Name":"海","Id":"x","Type":"Audio"}],"TotalRecordCount":9777}"""
            else empty
        }
        assertEquals(9777,api.load(Query(Kind.ALL)).total)
        assertEquals("x",api.load(Query(Kind.SEARCH,"海")).items.single().id)
        server.takeRequest()
        server.takeRequest()
        assertEquals("海",server.takeRequest().requestUrl!!.queryParameter("SearchTerm"))
    }

    @Test fun countFallbackDoesNotInventUnknownTotal() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"1","Type":"Audio"}],"TotalRecordCount":8206}"""))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"2","Type":"MusicAlbum"}],"TotalRecordCount":86}"""))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"3","Type":"MusicArtist"}]}"""))
        val stats = api.resources()
        assertEquals(listOf("8,206","86","—"),stats.musicTotals().map { it.second })
        assertEquals("u1",server.takeRequest().requestUrl?.queryParameter("UserId"))
        repeat(3) { assertEquals("1",server.takeRequest().requestUrl?.queryParameter("Limit")) }
    }

    @Test fun typedEmptyNoticesAndNoSearchExpansion() = runBlocking {
        var visible = true
        serve {
            if (it.encodedPath.endsWith("/Views") && visible) """{"Items":[{"Id":"m","CollectionType":"music"}]}"""
            else empty
        }
        assertTrue(api.load(Query(Kind.SEARCH,"找不到")).items.isEmpty())
        assertEquals(1,server.requestCount)
        assertTrue(api.load(Query(Kind.RECENT)).notice.orEmpty().contains("1 个音乐库"))
        visible = false
        assertTrue(api.load(Query(Kind.ALL)).notice.orEmpty().contains("没有可见的音乐库"))
    }

    @Test fun alternateAudioFilterAndNoRetryOnDenied() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        val failure = runCatching { api.load(Query(Kind.ALL)) }.exceptionOrNull()
        assertEquals(403,(failure as ApiFailure).status)
        assertEquals(1,server.requestCount)
        serve {
            if (it.queryParameter("MediaTypes") == "Audio") """{"Items":[{"Id":"audio","MediaType":"Audio"}],"TotalRecordCount":1}"""
            else empty
        }
        assertEquals("audio",api.load(Query(Kind.RECENT)).items.single().id)
    }
}
