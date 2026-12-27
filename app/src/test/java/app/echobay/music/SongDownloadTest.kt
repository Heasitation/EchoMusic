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

    @Test fun writeFailureHasLocalCodeAndHidesFilePath() {
        MockWebServer().use { web ->
            web.enqueue(MockResponse().setBody("fLaC"))
            val failure = runCatching { copyOriginal(song(web).call(),4,
                { throw java.io.IOException("/private/destination") }) { _,_ -> } }.exceptionOrNull()
            assertEquals("F07",(failure as ApiFailure).issue.code)
            assertNull(failure.status)
            assertFalse(failure.userMessage().contains("private"))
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
                val expected = listOf("HTTP 403","R06 · HTTP 302","DL01","DL01","DL02")[i]
                assertEquals(expected,(error as ApiFailure).issue.code)
                if (i >= 2) assertNull(error.status)
            }
            assertEquals(cases.size,web.requestCount)
        }
    }

    @Test fun closeFailureIsLocalAndDoesNotMaskTruncation() {
        MockWebServer().use { web ->
            for (expected in listOf(4L,8L)) {
                web.enqueue(MockResponse().setChunkedBody("fLaC",4))
                val target = object : ByteArrayOutputStream() {
                    override fun close() { throw java.io.IOException("/private/destination") }
                }
                val error = runCatching { copyOriginal(song(web).call(),expected,{ target }) { _,_ -> } }.exceptionOrNull()
                assertTrue(error is ApiFailure)
                assertEquals(if (expected == 4L) "F07" else "DL03",(error as ApiFailure).issue.code)
                assertFalse(error.userMessage().contains("private"))
            }
        }
    }
}
