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

    @Test fun reportSeparatesStrmFromAudioAndNeverIncludesPrivateFields() = runBlocking {
        serve { url ->
            when {
                url.encodedPath.endsWith("/Views") -> """{"Items":[{"Id":"hidden","CollectionType":"movies"},{"Id":"album","CollectionType":"music"}]}"""
                url.queryParameter("ParentId") == "album" -> """{"Items":[
                    {"Id":"secret-one","Name":"private-title","Type":"Audio","Container":"strm"},
                    {"Id":"secret-two","MediaSources":[{"Path":"https://private.example/test.STRM?key=test","MediaStreams":[{"Type":"Audio"}]}]},
                    {"Id":"secret-three","Type":"Movie","MediaType":"Video","MediaStreams":[{"Type":"Audio"}]}
                ]}"""
                else -> empty
            }
        }
        val report = api.diagnoseCatalog()
        assertTrue(report.contains("单曲类型 · 返回空列表"))
        assertTrue(report.contains("返回 3 条，识别单曲 1，文件夹 0，视频标记 1"))
        assertTrue(report.contains("含音轨 2，STRM 标记 2，其中未识别为单曲 1"))
        for (privateValue in listOf("secret","private","album","local-auth","hidden","u1","test.STRM"))
            assertFalse(report.contains(privateValue))
        repeat(server.requestCount) {
            val request = server.takeRequest()
            assertNotEquals("hidden",request.requestUrl!!.queryParameter("ParentId"))
            assertEquals("GET",request.method)
        }
    }

    @Test fun diagnosticsStopWhenDenied() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(api.diagnoseCatalog().contains("HTTP 403"))
        assertEquals(1,server.requestCount)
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
        assertEquals(listOf("0","0"),stats.musicTotals().map { it.second })
        assertEquals(2,stats.musicTotals().size)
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

    @Test fun verifiedMusicTotals() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"1","Type":"Audio"}],"TotalRecordCount":8206}"""))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"2","Type":"MusicAlbum"}],"TotalRecordCount":86}"""))
        val stats = api.resources()
        assertEquals(listOf("8,206","86"),stats.musicTotals().map { it.second })
        for (type in listOf("Audio","MusicAlbum")) {
            val req = server.takeRequest()
            assertTrue(req.requestUrl!!.encodedPath.endsWith("Users/u1/Items"))
            assertEquals(type,req.requestUrl!!.queryParameter("IncludeItemTypes"))
        }
    }

    @Test fun ignoreFalseGlobalAndEmptyTotals() = runBlocking {
        serve {
            when {
                it.encodedPath.endsWith("/Counts") -> """{"SongCount":11940,"AlbumCount":11940}"""
                it.encodedPath.endsWith("/Views") -> """{"Items":[{"Id":"f","CollectionType":"movies"}]}"""
                it.queryParameter("IncludeItemTypes") == "MusicAlbum" -> """{"Items":[{"Id":"f","Type":"Movie"}],"TotalRecordCount":11940}"""
                else -> """{"Items":[],"TotalRecordCount":11940}"""
            }
        }
        assertEquals(ResourceCounts(0,0),api.resources())
        repeat(server.requestCount) { assertFalse(server.takeRequest().path!!.contains("Counts")) }
    }

    @Test fun failedViewsProbeNeverConfirmsAnEmptyLibrary() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                if (url.encodedPath.endsWith("/Views")) return MockResponse().setResponseCode(504)
                return MockResponse().setBody(empty)
            }
        }
        val issues = mutableMapOf<Kind,String>()
        val counts = api.resources { kind,message -> issues[kind] = message }
        assertNull(counts.songs)
        assertTrue(issues.getValue(Kind.ALL).contains("504"))
        assertEquals("上次统计" to "751 首",counts.copy(previousSongs = 751L).musicTotals().first())
    }

    @Test fun unknownSongsKeepExactAlbumCountAndPermissionReason() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Type":"MusicAlbum","Id":"ab"}],"TotalRecordCount":39155}"""))
        val problems = mutableMapOf<Kind,String>()
        val stats = api.resources { kind, message -> problems[kind] = message }
        assertEquals(listOf("歌曲" to "未统计","专辑" to "39,155"),stats.musicTotals())
        assertTrue(problems.getValue(Kind.ALL).contains("403"))
    }

    @Test fun rateLimitBeforeExactSongsStopsProbingAndUnauthorizedStillFails() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        val limited = runCatching { api.resources() }.exceptionOrNull()
        assertEquals(429,(limited as ApiFailure).status)
        assertEquals(1,server.requestCount)

        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"1","Type":"Audio"}],"TotalRecordCount":82}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        val expired = runCatching { api.resources() }.exceptionOrNull()
        assertEquals(401,(expired as ApiFailure).status)
        assertEquals(3,server.requestCount)
    }

    @Test fun unavailableStatisticsAreUnknown() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Type":"MusicAlbum","Id":"ab"}]}"""))
        assertEquals(ResourceCounts(null,null),api.resources())
    }

    @Test fun playlistsUseUserFavorites() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Type":"Playlist","Id":"list","UserData":{"IsFavorite":true}}],"TotalRecordCount":1}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        api.favorite("list",true)
        val saved = api.load(Query(Kind.SAVED_PLAYLISTS))
        assertTrue(saved.items.single().favorite)
        api.favorite("list",false)
        assertEquals("POST",server.takeRequest().method)
        val req = server.takeRequest().requestUrl!!
        assertEquals("IsFavorite",req.queryParameter("Filters"))
        assertEquals("Playlist",req.queryParameter("IncludeItemTypes"))
        assertEquals("DELETE",server.takeRequest().method)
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

    @Test fun rejectUnknownMoviesEpisodesAndMusicVideosAcrossEntryPoints() = runBlocking {
        serve { """{"Items":[
          {"Id":"x","Name":"Unknown"},
          {"Id":"v","Type":"Movie","MediaType":"Audio"},
          {"Id":"e","Type":"Episode","Artists":["A"]},
          {"Id":"m","Type":"MusicVideo","Artists":["A"]},
          {"Id":"y","MediaType":"Video","AlbumId":"a","Artists":["A"]},
          {"Id":"n","Name":"Concert","Artists":["A"],"Container":"mkv"},
          {"Id":"z","Type":"Audio","MediaType":"Video"},
          {"Id":"s","Type":"Audio","Name":"Song","MediaType":"Audio"}
        ],"TotalRecordCount":11940}""" }
        for (kind in listOf(Kind.ALL,Kind.RECENT,Kind.FAVORITES,Kind.SEARCH,Kind.HISTORY,Kind.PLAYLIST,Kind.ARTIST)) {
            val page = api.load(Query(kind,"play"))
            assertEquals(listOf("s"),page.items.map { it.id })
            assertFalse(page.exactTotal)
        }
        assertEquals(null,api.resources().songs)
        val feed = api.discover(api.load(Query(Kind.RECENT)).items)
        assertTrue((feed.daily + feed.history + feed.picks).all { it.id == "s" })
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

    @Test fun sharedMediaFilterWorksGloballyAndInsideMusicView() = runBlocking {
        for (scoped in listOf(false,true)) {
            val client = Emby(api.account)
            serve { url ->
                when {
                    url.encodedPath.endsWith("/Views") -> """{"Items":[{"Id":"m","CollectionType":"music"}]}"""
                    url.encodedPath == "/library/emby/Items" && url.queryParameter("UserId") == "u1" &&
                        url.queryParameter("ParentId") == (if (scoped) "m" else null) &&
                        url.queryParameter("MediaTypes") == "Audio" && url.queryParameter("IncludeItemTypes") == null ->
                        """{"Items":[{"Id":"song","MediaType":"Audio","Container":"strm"}],"TotalRecordCount":42}"""
                    else -> empty
                }
            }
            assertEquals(42L,client.resources().songs)
            val before = server.requestCount
            assertEquals("song",client.load(Query(Kind.SEARCH,"海")).items.single().id)
            assertEquals(before + 1,server.requestCount)
        }
    }

    @Test fun searchOnlyServerKeepsKeywordAndDoesNotInventTotals() = runBlocking {
        serve { url ->
            if (url.queryParameter("SearchTerm") == "海 & 月" && url.queryParameter("MediaTypes") == "Audio" &&
                url.queryParameter("UserId") == "u1")
                """{"Items":[{"Id":"s${url.queryParameter("StartIndex")}","Type":"Audio"}],"TotalRecordCount":2}"""
            else empty
        }
        assertTrue(api.load(Query(Kind.ALL)).items.isEmpty())
        val q = Query(Kind.SEARCH,"海 & 月")
        assertEquals("s0",api.load(q,0,1).items.single().id)
        val before = server.requestCount
        assertEquals("s1",api.load(q,1,1).items.single().id)
        assertEquals(before + 1,server.requestCount)
        assertNull(api.resources().songs)
    }
}
