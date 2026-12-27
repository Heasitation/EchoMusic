package app.echobay.music

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*

class PortalMusicTest {
    @Test fun cancellingBlockedSearchReleasesCatalogForNextTerm() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        reply("""{"items":[{"id":8,"itemKind":"MUSIC_AUDIO","sources":[{"id":14,"name":"新歌"}]}],"hasMore":false}""")
        val old = launch(Dispatchers.IO) { api.load(Query(Kind.SEARCH,"旧")) }
        try {
            val first = server.takeRequest(5,java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("旧",first?.requestUrl?.queryParameter("q"))
            old.cancel()
            val fresh = withTimeout(4000) { api.load(Query(Kind.SEARCH,"新")) }
            assertEquals("ep_14",fresh.items.single().id)
            assertEquals("新",server.takeRequest(1,java.util.concurrent.TimeUnit.SECONDS)?.requestUrl?.queryParameter("q"))
        } finally { old.cancelAndJoin() }
    }

    private val server = MockWebServer()
    private lateinit var api: Emby
    @Before fun setup() {
        server.start()
        api = Emby(Account(server.url("/").toString(),"listener","u","test-token","phone",usePortal = true))
    }
    @After fun stop() = server.shutdown()
    private fun reply(json: String) = server.enqueue(MockResponse().setBody(json))

    @Test fun onlyExactHostOrExplicitChoice() {
        assertTrue(knownPortal("https://ccemby.eu.org/emby"))
        assertFalse(knownPortal("https://ccemby.eu.org.example.org"))
        assertFalse(api.account.copy(usePortal = false).portalMusic)
    }

    @Test fun searchExpandsSourcesAndPreservesOffsets() = runBlocking {
        reply("""{"items":[{"id":9,"category":"MOVIE"},{"id":7,"category":"MUSIC","title":"海"}],"hasMore":true}""")
        reply("""{"item":{"id":7,"category":"MUSIC","sources":[{"id":11,"name":"海 1","durationSeconds":123.5},
            {"id":12,"locked":true},{"id":13,"name":"海 2"}]}}""")
        reply("""{"items":[{"id":8,"itemKind":"MUSIC_AUDIO","sources":[{"id":14,"name":"海 3"}]}],"hasMore":false}""")
        val q = Query(Kind.SEARCH,"海 & 月")
        val first = api.load(q,0,1)
        assertEquals("ep_11",first.items.single().id)
        assertEquals(123500L,first.items.single().duration)
        assertFalse(first.exactTotal)
        val second = api.load(q,1,5)
        assertEquals(listOf("ep_13","ep_14"),second.items.map { it.id })
        assertEquals(3,second.total)
        assertTrue(second.exactTotal)
        val browse = server.takeRequest()
        assertEquals("/api/user/media",browse.requestUrl!!.encodedPath)
        assertEquals("MUSIC",browse.requestUrl!!.queryParameter("category"))
        assertEquals("海 & 月",browse.requestUrl!!.queryParameter("q"))
        assertEquals("test-token",browse.getHeader("X-Emby-Token"))
        assertEquals("phone",browse.getHeader("X-Emby-Device-Id"))
        assertEquals("/api/user/media/7",server.takeRequest().path)
        assertEquals("2",server.takeRequest().requestUrl!!.queryParameter("page"))
    }

    @Test fun playbackNegotiatesPreferredRouteWithoutStoringUrl() {
        reply("""{"PreferredRouteCode":"B","MediaSources":[{"XRouteCode":"A","Path":"/wrong"},
            {"XRouteCode":"B","DirectStreamUrl":"/gateway/audio?sample=1"}]}""")
        server.enqueue(MockResponse().setResponseCode(206).setBody("music"))
        val url = api.stream("ep_13","session",0)
        assertFalse(url.toString().contains("sample"))
        Network.streamClient { api.account }.newCall(Request.Builder().url(url).header("Range","bytes=0-4").build())
            .execute().use { assertEquals("music",it.body!!.string()) }
        val info = server.takeRequest()
        assertEquals("POST",info.method)
        assertEquals("/emby/Items/ep_13/PlaybackInfo?WebPortal=1",info.path)
        val stream = server.takeRequest()
        assertEquals("/gateway/audio?sample=1",stream.path)
        assertEquals("bytes=0-4",stream.getHeader("Range"))
        assertNull(stream.getHeader("X-Emby-Token"))
    }

    @Test fun permissionFailureStopsAndNoFakeZero() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(403,(runCatching { api.load(Query(Kind.ALL)) }.exceptionOrNull() as ApiFailure).status)
        assertEquals(1,server.requestCount)
    }

    @Test fun repeatedPageTerminatesAndSkipsLockedTracks() = runBlocking {
        repeat(2) { reply("""{"items":[{"id":1,"category":"MUSIC","sources":[{"id":2,"name":"A"},{"id":3,"name":"B","locked":true}]}],"hasMore":true}""") }
        val rows = api.load(Query(Kind.RECENT))
        assertEquals("ep_2",rows.items.single().id)
        assertEquals(2,server.requestCount)
    }

    @Test fun scansAllPortalCollectionsIndependentlyOfScrollingAndFiltersLockedSongs() = runBlocking {
        reply("""{"items":[{"id":1,"category":"MUSIC","sources":[{"id":11,"name":"One"},{"id":12,"name":"Two"}]}]}""")
        reply("""{"items":[{"id":2,"category":"MUSIC","locked":true},{"id":3,"category":"MOVIE"}],"hasMore":true}""")
        reply("""{"items":[{"id":4,"category":"MUSIC"}],"hasMore":false}""")
        reply("""{"item":{"id":4,"category":"MUSIC","sources":[{"id":12,"name":"Two"},{"id":13,"name":"Three"},{"id":14,"name":"Four","locked":true}]}}""")
        val events = api.scanLibrary(true).toList()
        assertNull(events.last().problem)
        assertEquals(listOf("ep_11","ep_12","ep_13"),events.flatMap { it.rows }.map { it.id })
        for (page in 1..3) assertEquals(page.toString(),server.takeRequest().requestUrl!!.queryParameter("page"))
        assertEquals("/api/user/media/4",server.takeRequest().path)
    }

    @Test fun unknownDirectoryTotalFinishesOnlyAtARealEnd() = runBlocking {
        reply("""{"items":[{"id":1,"sources":[{"id":11,"name":"One"}]}]}""")
        reply("""{"items":[]}""")
        val complete = api.scanLibrary(false).toList()
        assertNull(complete.last().problem)
        assertEquals(1,complete.sumOf { it.rows.size })
        reply("""{"totalCount":2,"items":[{"id":1,"sources":[{"id":11,"name":"One"}]}],"hasMore":true}""")
        reply("""{"items":[],"hasMore":false}""")
        assertTrue(api.scanLibrary(false).toList().last().problem!!.startsWith("D05"))
    }

    @Test fun stuckPortalIsReportedAsPartial() = runBlocking {
        repeat(2) { reply("""{"items":[{"id":9,"category":"MUSIC","sources":[{"id":10,"name":"A"}]}],"hasMore":true}""") }
        val events = api.scanLibrary(true).toList()
        assertEquals(1,events.flatMap { it.rows }.size)
        assertTrue(events.last().problem!!.startsWith("D04"))
    }

    @Test fun countsKeepDirectoriesSeparateFromTracks() = runBlocking {
        reply("""{"totalCount":99,"items":[{"id":1,"category":"MUSIC","sources":[{"id":2,"name":"A"},{"id":3,"name":"B"}]},
            {"id":2,"category":"MUSIC","sources":[{"id":4,"name":"C"}]},
            {"id":3,"category":"MUSIC","sources":[{"id":5,"name":"D"}]},
            {"id":4,"category":"MUSIC","sources":[{"id":6,"name":"E"}]}],"hasMore":true}""")
        assertEquals(listOf("歌曲" to "未统计","音乐目录" to "99"),api.resources().musicTotals())
    }

    @Test fun partialPageNeverPresentsEightAsATotalOrFetchesSongDetails() = runBlocking {
        val songs = (1..8).joinToString { """{"id":$it,"name":"Song $it"}""" }
        reply("""{"totalCount":11940,"items":[{"id":1,"sources":[$songs]}],"hasMore":true}""")
        val stats = api.resources()
        assertNull(stats.songs)
        assertEquals(listOf("歌曲" to "未统计","音乐目录" to "11,940"),stats.musicTotals())
        reply("""{"items":[{"id":1}],"hasMore":false}""")
        assertEquals(listOf("歌曲" to "未统计","音乐目录" to "未统计"),api.resources().musicTotals())
        assertEquals(2,server.requestCount)
    }

    @Test fun onlyCompleteDirectoryCanSupplyExactSongTotals() = runBlocking {
        reply("""{"totalCount":1,"items":[{"id":1,"sources":[{"id":2,"name":"A"},{"id":3,"name":"B"},{"id":4,"locked":true}]}],"hasMore":false}""")
        assertEquals(listOf("歌曲" to "2","音乐目录" to "1"),api.resources().musicTotals())
        reply("""{"totalCount":0,"items":[],"hasMore":false}""")
        assertEquals(0L,api.resources().songs)
        reply("""{"totalCount":11940,"items":[],"hasMore":false}""")
        assertNull(api.resources().songs)
        reply("""{"totalCount":11940,"items":[],"hasMore":false}""")
        assertTrue(api.scanLibrary(true).toList().last().problem!!.startsWith("D05"))
    }

    @Test fun onlyLibrariesContainingPortalTracksNeedAFreshCache() {
        val standard = Emby(api.account.copy(user = "other",usePortal = false))
        val mixed = combine(listOf(standard,api))
        assertEquals(standard.account.keyId,standard.libraryCacheKey)
        assertNotEquals(api.account.keyId,api.libraryCacheKey)
        assertNotEquals(mixed.account.keyId,mixed.libraryCacheKey)
    }

    @Test fun routeLabelsAreNotTracksAcrossBrowseSearchScanAndStats() = runBlocking {
        val page = """{"items":[
            {"id":1,"category":"MUSIC","title":"可否不再伤痛","artist":"甲","durationSeconds":180,
             "sources":[{"id":11,"name":"线路一"},{"id":12,"name":"线路二"},{"id":13,"name":"线路三"}]},
            {"id":2,"category":"MUSIC","title":"再也遇不到那个对的人",
             "sources":[{"id":21,"name":"线路一","locked":true},{"id":23,"name":"线路三"},
                        {"id":24,"name":"线路四"},{"id":22,"name":"线路二"}]}
        ],"totalCount":2,"hasMore":false}"""
        repeat(4) { reply(page) }
        val rows = api.scanLibrary(true).toList().flatMap { it.rows }
        assertEquals(listOf("可否不再伤痛","再也遇不到那个对的人"),rows.map { it.title })
        assertEquals(listOf("ep_11","ep_23"),rows.map { it.id })
        assertEquals("甲",rows.first().artist)
        assertEquals("",rows.first().album)
        assertEquals(180000L,rows.first().duration)
        assertEquals(rows,api.load(Query(Kind.ALL)).items)
        assertEquals(rows,api.load(Query(Kind.SEARCH,"歌")).items)
        assertEquals(2L,api.resources().songs)
    }

    @Test fun detailCanSupplyOneRouteWithoutHidingRealTracksOrNamesakes() = runBlocking {
        reply("""{"items":[{"id":1,"title":"同名","artist":"甲","category":"MUSIC"},
            {"id":2,"title":"同名","artist":"乙","sources":[{"id":21,"name":"线路 ２"}]},
            {"id":3,"title":"精选","sources":[{"id":31,"name":"线路上的风景"},{"id":32,"name":"夜曲"}]},
            {"id":4,"title":"锁定","sources":[{"id":41,"name":"线路一","locked":true}]}],"hasMore":false}""")
        reply("""{"item":{"id":1,"sources":[{"id":11,"name":"线路一"}]}}""")
        val songs = api.load(Query(Kind.RECENT)).items
        assertEquals(listOf("同名","同名","线路上的风景","夜曲"),songs.map { it.title })
        assertEquals(listOf("甲","乙"),songs.take(2).map { it.artist })
        assertEquals("精选",songs.last().album)
    }

    private val alternatives = listOf(PortalRoute("ep_11","线路一"),PortalRoute("ep_22","线路二"))
    private fun stream(session: String, pinned: String = "", range: String = "bytes=0-", network: String = "wifi"): String {
        val url = api.stream("ep_11",session,0).withRoutes(alternatives,pinned)
        val client = Network.routedClient({ network }) { api.account }
        return client.newCall(Request.Builder().url(url).header("Range",range).build()).execute().use {
            if (!it.isSuccessful) "HTTP ${it.code}" else it.body!!.string()
        }
    }

    @Test fun unsafe302FallsBackWithinSourceWithoutForwardingCredentials() {
        reply("""{"MediaSources":[{"Path":"/one"},{"Path":"/two"}]}""")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","http://name:pass@localhost/unsafe"))
        reply("music")
        assertEquals("music",stream("unsafe"))
        assertEquals(3,server.requestCount)
        server.takeRequest()
        assertEquals("/one",server.takeRequest().path)
        val retry = server.takeRequest()
        assertEquals("/two",retry.path)
        assertNull(retry.getHeader("X-Emby-Token"))
        assertEquals("bytes=0-",retry.getHeader("Range"))
    }

    @Test fun sourceFallbackLearnsPerNetworkAndHonorsManualSelection() {
        repeat(5) { index ->
            reply("""{"MediaSources":[{"Path":"/audio$index"}]}""")
            if (index == 0) server.enqueue(MockResponse().setResponseCode(503)) else reply("music")
        }
        assertEquals("music",stream("first"))
        assertEquals("ep_22",PortalRouting.active("first"))
        assertEquals("music",stream("again"))
        assertEquals("music",stream("other",network = "cellular"))
        assertEquals("music",stream("pin","ep_11"))
        for (id in listOf(11,22,22,11,11)) {
            assertEquals("/emby/Items/ep_$id/PlaybackInfo?WebPortal=1",server.takeRequest().path)
            server.takeRequest()
        }
    }

    @Test fun noCrossSourceByteSplicingOrPermissionRetries() {
        reply("""{"MediaSources":[{"Path":"/audio"}]}""")
        reply("ok")
        assertEquals("ok",stream("partial"))
        reply("""{"MediaSources":[{"Path":"/audio"}]}""")
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { stream("partial",range = "bytes=1024-") }.isFailure)
        assertEquals(4,server.requestCount)
        server.enqueue(MockResponse().setResponseCode(403))
        val failure = runCatching { stream("denied") }.exceptionOrNull()
        assertEquals(403,(failure as ApiFailure).status)
        assertEquals(5,server.requestCount)
    }

    @Test fun routeMetadataSurvivesIndexAndSkipsLockedSources() = runBlocking {
        reply("""{"items":[{"id":1,"title":"歌","category":"MUSIC","sources":[
            {"id":11,"name":"线路一"},{"id":12,"name":"线路三","locked":true},
            {"id":22,"name":"线路二"}]}],"hasMore":false}""")
        val song = api.load(Query(Kind.ALL)).items.single()
        assertEquals(alternatives,song.portalRoutes)
        assertEquals(alternatives,unpackEntries(packEntries(listOf(song))).single().portalRoutes)
    }

    @Test fun emptyChunkedResponseDoesNotWinAndManualModeDoesNotSwitchSource() {
        reply("""{"MediaSources":[{"Path":"/empty"},{"Path":"/good"}]}""")
        server.enqueue(MockResponse().setChunkedBody("",1))
        reply("audio")
        assertEquals("audio",stream("empty","ep_22"))
        assertEquals("ep_22",PortalRouting.active("empty"))
        reply("""{"MediaSources":[{"Path":"/down"}]}""")
        server.enqueue(MockResponse().setResponseCode(502))
        assertTrue(runCatching { stream("manual-failed","ep_22") }.isFailure)
        assertEquals(5,server.requestCount)
    }
}
