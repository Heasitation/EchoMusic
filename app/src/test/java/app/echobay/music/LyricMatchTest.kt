package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LyricMatchTest {
    private val song = Entry("private-id","风吹过 (feat. 小夏)","阿明 / 小夏","夏夜",
        null,181000,false,"FLAC","Audio",1)

    @Test fun fallsBackWithoutAlbumAndScoresVersions() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setBody("""[
                {"trackName":"风吹过","artistName":"其他人","duration":181,"syncedLyrics":"[00:02]翻唱"},
                {"trackName":"风吹过 (Live)","artistName":"阿明","duration":181,"syncedLyrics":"[00:02]现场"},
                {"trackName":"风吹过","artistName":"阿明","duration":310,"syncedLyrics":"[00:02]超长"},
                {"trackName":"风吹过","artistName":"阿明","duration":181,"plainLyrics":"未同步"},
                {"trackName":"风吹过","artistName":"阿明","duration":187,"syncedLyrics":"[00:02]合集"},
                {"trackName":"風吹過","artistName":"阿明、 小夏","albumName":"夏夜","duration":181.3,"syncedLyrics":"[00:02]命中"}
            ]"""))
            val result = LyricLibrary(onlineBase = server.url("/api/get")).online(song)!!
            assertEquals("命中",result.rows.single().text)
            assertEquals("逐行时间轴",result.mode)
            assertEquals(2,server.requestCount)
            val get = server.takeRequest().requestUrl!!
            assertEquals("阿明",get.queryParameter("artist_name"))
            val search = server.takeRequest()
            assertEquals("/api/search",search.requestUrl!!.encodedPath)
            assertEquals("风吹过",search.requestUrl!!.queryParameter("track_name"))
            assertNull(search.requestUrl!!.queryParameter("album_name"))
            assertNull(search.getHeader("X-Emby-Token"))
            assertFalse(search.path!!.contains(song.id))
        }
    }

    @Test fun recoversFilenameAndPrefersSyncedSearchOverPlain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"duration":181,"plainLyrics":"Plain"}"""))
            server.enqueue(MockResponse().setBody("[]"))
            server.enqueue(MockResponse().setBody("""[{"name":"North Wind","artistName":"River & Echo",
                "duration":185,"syncedLyrics":"[00:03.05]Matched"}]"""))
            val result = LyricLibrary(onlineBase = server.url("/api/get"))
                .online(song.copy(title = "River - North Wind.flac",artist = ""))!!
            assertEquals(3050L,result.rows.first().start)
            assertEquals(3,server.requestCount)
            val get = server.takeRequest().requestUrl!!
            assertEquals("River",get.queryParameter("artist_name"))
            assertEquals("North Wind",get.queryParameter("track_name"))
            server.takeRequest()
            assertEquals(setOf("track_name"),server.takeRequest().requestUrl!!.queryParameterNames)
        }
    }

    @Test fun rejectsMismatchesAndAmbiguousTracks() {
        val parser = LyricMatch(song)
        val wrong = JSONObject("""{"trackName":"风吹过 Remix","artistName":"阿明","duration":181,"syncedLyrics":"[00:01]混音"}""")
        assertNull(parser.candidate(wrong,true))
        assertNull(parser.candidate(wrong.put("trackName","风吹过").put("duration",200),false))
        val anonymous = LyricMatch(song.copy(artist = ""))
        assertNull(anonymous.candidate(wrong.put("duration",181),false))
        assertNotNull(anonymous.candidate(wrong.put("albumName","夏夜"),false))
    }

    @Test fun respectsThrottlingAndRetainsPlainFallback() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"plainLyrics":"原文","duration":181}"""))
            server.enqueue(MockResponse().setResponseCode(429))
            val repo = LyricLibrary(onlineBase = server.url("/api/get"))
            assertEquals("原文",repo.online(song)!!.rows.single().text)
            assertNull(repo.online(song))
            assertEquals(2,server.requestCount)
        }
    }
}
