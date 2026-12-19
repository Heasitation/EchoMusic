package app.echobay.music

import java.io.ByteArrayOutputStream
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class SongDownloadTest {
    private val row = Entry("song_7","One/Two","Singer","Album",null,30000,false,"FLAC","Audio",1)
    private fun song(server: MockWebServer): DownloadSong {
        val endpoint = server.url("/line").toString()
        return DownloadSong(Emby(Account("https://music.example","name","id","test","device",
            ServerLines("same",listOf(ServerLine(endpoint,"line")),endpoint))),row)
    }

    @Test fun downloadUsesSelectedEndpointAndKeepsSourceBytes() {
        MockWebServer().use { web ->
            val download = song(web)
            assertEquals("Singer - One_Two.flac",download.name)
            web.enqueue(MockResponse().setHeader("Content-Type","audio/flac").setBody("fLaC-data"))
            val out = ByteArrayOutputStream()
            assertEquals(9L,copyOriginal(download.call(),9,{ assertEquals("audio/flac",it); out }) { _,_ -> })
            assertEquals("fLaC-data",out.toString())
            val request = web.takeRequest()
            assertEquals("/line/emby/Items/song_7/Download",request.path)
            assertEquals("test",request.getHeader("X-Emby-Token"))
            assertTrue(runCatching { download.copy(row=row.copy(type="Movie")).call() }.isFailure)
        }
    }

    @Test fun rejectedDownloadsNeverTryAPlaybackStreamOrWriteAnErrorPage() {
        MockWebServer().use { web ->
            val download = song(web)
            val cases = listOf(MockResponse().setResponseCode(403),
                MockResponse().setResponseCode(302).setHeader("Location","/login"),
                MockResponse().setBody("<html>login</html>"),
                MockResponse().setBody("fLaC").setHeader("Content-Type","video/mp4"),
                MockResponse().setBody("fLaC"))
            for ((i,response) in cases.withIndex()) {
                web.enqueue(response)
                val error = runCatching { copyOriginal(download.call(),if (i == 4) 7 else 0,
                    { error("unexpected write") }) { _,_ -> } }.exceptionOrNull()
                assertTrue(error is ApiFailure)
            }
            assertEquals(cases.size,web.requestCount)
        }
    }
}
