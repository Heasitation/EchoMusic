package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

class UpgradeTest {
    private val song = Entry("two","晴天","River","夏日",null,212000,false,"FLAC","Audio",2,"a",listOf("Pop"),3,9.0)

    @Test fun publicChartLookup() = runBlocking {
        MockWebServer().use { web ->
            web.enqueue(MockResponse().setBody("""{"feed":{"results":[{"name":"晴天","artistName":"River"},{"name":"Ocean","artistName":"Lin"}]}}"""))
            web.enqueue(MockResponse().setBody("""{"Items":[{"Id":"wrong","Type":"Audio","Name":"晴天","Artists":["Lake"]},{"Id":"video","Type":"MusicVideo","Name":"晴天","Artists":["River"]},{"Id":"ok","Type":"Audio","Name":"晴天","Artists":["River"]}]}"""))
            web.start()
            val charts = PublicCharts(feeds = listOf("Apple Music" to web.url("/feed").toString()))
            val api = Emby(Account(web.url("/server").toString(),"music","1","personal","device"))
            var final = listOf<String>()
            charts.resolve(api,listOf(song.copy(title = "Ocean", artist = "Lin"))) { result, label ->
                final = result.map { it.id }
                assertEquals("Apple Music",label)
            }
            assertEquals(listOf("ok","two"),final)
            val public = web.takeRequest()
            assertNull(public.getHeader("X-Emby-Token"))
            assertNull(public.getHeader("Authorization"))
            val private = web.takeRequest()
            assertEquals("personal",private.getHeader("X-Emby-Token"))
            assertEquals("晴天",private.requestUrl?.queryParameter("SearchTerm"))
            assertEquals(2,charts.chart()!!.second.size)
            assertEquals(2,web.requestCount)
        }
    }

    @Test fun avoidWrongVersion() {
        val entry = PublicCharts.parse("""{"feed":{"entry":[{"im:name":{"label":"晴天"},"im:artist":{"label":"RIVER"}}]}}""").single()
        assertNull(entry.match(listOf(song.copy(title = "晴天 (Live)"),song.copy(artist = "Other"))))
        assertEquals(song,entry.match(listOf(song)))
    }

    @Test fun encryptedCache() = runBlocking {
        val dir = Files.createTempDirectory("shelves").toFile()
        try {
            val cache = LibraryCache(dir) { SecretKeySpec(ByteArray(32),"AES") }
            val q = Query(Kind.RECENT)
            val snap = ShelfSnapshot(listOf(song),listOf(song.copy(type = "MusicAlbum")),60,
                Discovery(listOf(song),live = listOf(song),liveLabel = "Apple Music"),125)
            cache.write("one",q,snap)
            assertEquals(snap,cache.read("one",q))
            assertNull(cache.read("two",q))
            val f = dir.walk().first { it.isFile }
            assertFalse(f.readText().contains("River"))
            f.appendBytes(byteArrayOf(1))
            assertNull(cache.read("one",q))
            cache.discard("one")
            assertFalse(f.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun creditAndStreamInfo() {
        val info = SongInfo(JSONObject("""{"ArtistItems":[{"Id":"88"}],"MediaStreams":[{"Type":"Audio","Codec":"flac","SampleRate":44100,"BitDepth":16}],"People":[{"Type":"Composer","Name":"D"}]}"""))
        val data = info.rows(song,LyricParser.text("[by:Tide]\n[00:00.00]作词：白\n[00:01.00]风","test"))
        assertEquals("88",info.artistId)
        assertEquals("白",data["作词"])
        assertEquals("D",data["作曲"])
        assertEquals("Tide",data["歌词制作"])
        assertTrue(data["原曲音频"].orEmpty().contains("44.1 kHz"))
    }
}
