package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EmbyTest {
    private val server = MockWebServer()
    private lateinit var api: Emby
    @Before fun setup() {
        server.start()
        api = Emby(Account(server.url("/music").toString(), "listener", "user01", "testtoken", "phone"))
    }
    @After fun stop() { server.shutdown() }

    @Test fun providerAddresses() {
        assertEquals("https://host.example:8920/sub", address("host.example:8920/sub/emby/"))
        assertEquals("http://music.example:8096", address("http://music.example:8096/web/index.html#!/home"))
        assertEquals("https://host.example/sub", address("https://host.example/sub/emby/web/"))
        assertTrue(runCatching { address("file:///tmp") }.isFailure)
        assertTrue(runCatching { address("https://a:b@host.example") }.isFailure)
    }

    @Test fun loginAndPage() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"User":{"Id":"u","Name":"听众"},"AccessToken":"sample"}"""))
        val account = Emby.login(server.url("/proxy/emby/").toString(), "听众", "p&+#", "phone")
        val login = server.takeRequest()
        assertEquals("/proxy/emby/Users/AuthenticateByName", login.path)
        assertEquals("POST", login.method)
        assertEquals("p&+#", JSONObject(login.body.readUtf8()).getString("Pw"))
        assertTrue(login.getHeader("Authorization")!!.contains("DeviceId=\"phone\""))
        assertNull(login.getHeader("X-Emby-Token"))
        server.enqueue(MockResponse().setBody("""{"TotalRecordCount":51,"Items":[{"Id":"15","Name":"海","Artists":["甲","乙"],"AlbumId":"7","AlbumPrimaryImageTag":"art","RunTimeTicks":1810000000,"UserData":{"IsFavorite":true}}]}"""))
        val result = Emby(account).load(Query(Kind.SEARCH, "海 + 星&月"), 50)
        val request = server.takeRequest()
        assertEquals("sample", request.getHeader("X-Emby-Token"))
        assertEquals("/proxy/emby/Users/u/Items", request.requestUrl!!.encodedPath)
        assertEquals("海 + 星&月", request.requestUrl!!.queryParameter("SearchTerm"))
        assertEquals("50", request.requestUrl!!.queryParameter("StartIndex"))
        assertEquals("Audio", request.requestUrl!!.queryParameter("IncludeItemTypes"))
        val song = result.items.single()
        assertEquals(181000L, song.duration)
        assertEquals("甲 / 乙", song.artist)
        assertTrue(song.favorite)
        assertTrue(song.artwork!!.contains("/Items/7/Images/Primary"))
        assertFalse(song.artwork!!.contains("sample"))
    }

    @Test fun playbackAndFavorite() = runBlocking {
        for (event in listOf("Start", "Pause", "Unpause", "TimeUpdate", "Stop")) {
            server.enqueue(MockResponse().setResponseCode(204))
            api.report("19", "stream", event, 23000, event == "Pause")
            val req = server.takeRequest()
            val body = JSONObject(req.body.readUtf8())
            val suffix = when (event) { "Start" -> ""; "Stop" -> "/Stopped"; else -> "/Progress" }
            assertEquals("/music/emby/Sessions/Playing$suffix", req.path)
            assertEquals(230000000L, body.getLong("PositionTicks"))
            assertEquals("stream", body.getString("PlaySessionId"))
            if (suffix == "/Progress") assertEquals(event, body.getString("EventName"))
        }
        for (liked in listOf(true, false)) {
            server.enqueue(MockResponse().setResponseCode(204))
            api.favorite("19", liked)
            val req = server.takeRequest()
            assertEquals(if (liked) "POST" else "DELETE", req.method)
            assertEquals("/music/emby/Users/user01/FavoriteItems/19", req.path)
        }
    }

    @Test fun streamAndRange() {
        val client = Network.streamClient { api.account }
        for (rate in listOf(0, -1, 64000, 128000, 192000, 256000, 320000)) {
            server.enqueue(MockResponse().setResponseCode(206).setBody("partial"))
            val url = api.stream("31", "session1", rate)
            assertNull(url.queryParameter("api_key"))
            client.newCall(Request.Builder().url(url).header("Range","bytes=10-16").build())
                .execute().use { assertEquals("partial", it.body!!.string()) }
            val req = server.takeRequest()
            assertEquals("testtoken", req.requestUrl!!.queryParameter("api_key"))
            assertEquals("session1", req.requestUrl!!.queryParameter("PlaySessionId"))
            assertEquals("bytes=10-16", req.getHeader("Range"))
            val path = when (rate) {
                0 -> "universal"
                -1 -> {
                    assertEquals("true",url.queryParameter("Static"))
                    assertNull(url.queryParameter("AudioCodec"))
                    assertNull(url.queryParameter("MaxStreamingBitrate"))
                    "stream"
                }
                else -> {
                    assertEquals("aac",url.queryParameter("AudioCodec"))
                    assertEquals(rate.toString(),url.queryParameter("AudioBitRate"))
                    assertEquals(rate.toString(),url.queryParameter("MaxStreamingBitrate"))
                    assertEquals("false",url.queryParameter("AllowAudioStreamCopy"))
                    "master.m3u8"
                }
            }
            assertEquals("/music/emby/Audio/31/$path", req.requestUrl!!.encodedPath)
        }
    }

    @Test fun providerPolicyAndDirectQuality() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"User":{"Id":"u","Policy":{"EnableAudioPlaybackTranscoding":false}},"AccessToken":"sample"}"""))
        val account = Emby.login(server.url("/").toString(),"name","pw","device")
        val restored = Profiles.decode(Profiles(listOf(account)).encode(),"device").saved.single()
        assertFalse(restored.canTranscodeAudio)
        assertEquals("universal",Emby(restored).stream("1","s",320000).pathSegments.last())
        assertEquals("stream",Emby(restored).stream("1","s",DIRECT_QUALITY).pathSegments.last())
        val song = api.parse(JSONObject("""{"Id":"1","Type":"Audio","Container":"flac"}"""))
        assertEquals("无损直放 · FLAC",directLabel(song,null))
        assertEquals("原文件直放",directLabel(song.copy(signal = TrackSignal("MP3")),null))
        assertEquals("原文件直放",directLabel(null,null))
    }

    @Test fun portalAndTranscodingSettingsSurviveTogether() {
        val profile = api.account.copy(usePortal = true,canTranscodeAudio = false)
        val restored = Profiles.decode(Profiles(listOf(profile)).encode(),profile.device).saved.single()
        assertTrue(restored.usePortal)
        assertFalse(restored.canTranscodeAudio)
        assertEquals("portal-stream",Emby(restored).stream("ep_1","s",320000).pathSegments.last())
    }

    @Test fun rejectExpired() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val e = runCatching { api.load(Query(Kind.ALL)) }.exceptionOrNull()
        assertEquals(401, (e as ApiFailure).status)
    }

    @Test fun realtime() {
        val notified = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"MessageType":"LibraryChanged","Data":{"ItemsAdded":["19"]}}""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }))
        val socket = api.watch({ notified.countDown() }, { closed.countDown() })
        assertTrue(notified.await(5, TimeUnit.SECONDS))
        assertEquals("/music/embywebsocket", server.takeRequest().requestUrl!!.encodedPath)
        socket.close(1000, "done")
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    @Test fun directAudioFallbackPreservesRangeAndSession() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(206).setBody("audio"))
        val client = Network.streamClient { api.account }
        val request = Request.Builder().url(api.stream("31","session1",0)).header("Range","bytes=4-8").build()
        client.newCall(request).execute().use { assertEquals("audio",it.body!!.string()) }
        assertTrue(server.takeRequest().requestUrl!!.encodedPath.endsWith("/universal"))
        val direct = server.takeRequest()
        assertEquals("/music/emby/Audio/31/stream",direct.requestUrl!!.encodedPath)
        assertEquals("true",direct.requestUrl!!.queryParameter("Static"))
        assertEquals("session1",direct.requestUrl!!.queryParameter("PlaySessionId"))
        assertEquals("bytes=4-8",direct.getHeader("Range"))
        assertEquals("testtoken",direct.getHeader("X-Emby-Token"))
        assertNull(direct.requestUrl!!.queryParameter("AudioCodec"))
    }

    @Test fun noFallbackForDeniedRateLimitedOrTranscodedRequests() {
        val client = Network.streamClient { api.account }
        for ((status,rate) in listOf(401 to 0,403 to 0,429 to 0,404 to 128000)) {
            server.enqueue(MockResponse().setResponseCode(status))
            val request = Request.Builder().url(api.stream("31","session1",rate)).build()
            client.newCall(request).execute().use { assertEquals(status,it.code) }
        }
        assertEquals(4,server.requestCount)
    }
}
