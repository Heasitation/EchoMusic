package app.echobay.music

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RedirectTest {
    private fun redirect(path: String, code: Int = 307) =
        MockResponse().setResponseCode(code).setHeader("Location",path)
    private fun account(web: MockWebServer) =
        Account(web.url("/music").toString(),"listener","uid","sample-session","phone")
    private fun download(web: MockWebServer) = DownloadSong(Emby(account(web)),
        Entry("song","Track","Artist","Album",null,0,false,"FLAC","Audio",1)).call()

    @Test fun downloadFollowsRelativeThenSignedCdnWithoutSharingCredentials() {
        MockWebServer().use { server ->
            MockWebServer().use { cdn ->
                server.enqueue(redirect("original"))
                server.enqueue(redirect(cdn.url("/file?sig=a%2Bb%3D").toString(),308))
                cdn.enqueue(MockResponse().setHeader("Content-Type","audio/flac").setBody("fLaC-data"))
                val out = ByteArrayOutputStream()
                assertEquals(9L,copyOriginal(download(server),9,{ out }) { _,_ -> })
                assertEquals("fLaC-data",out.toString())
                repeat(2) { assertEquals("sample-session",server.takeRequest().getHeader("X-Emby-Token")) }
                val final = cdn.takeRequest()
                assertEquals("/file?sig=a%2Bb%3D",final.path)
                assertEquals("identity",final.getHeader("Accept-Encoding"))
                assertNull(final.getHeader("X-Emby-Token"))
                assertNull(final.getHeader("Authorization"))
            }
        }
    }

    @Test fun loginPreservesPostAndBodyOnlyInsideConfiguredService() = runBlocking {
        MockWebServer().use { server ->
            val base = account(server).base
            server.enqueue(redirect("AuthenticateByName/"))
            server.enqueue(MockResponse().setBody("""{"User":{"Id":"u"},"AccessToken":"sample"}"""))
            assertEquals("u",Emby.login(base,"name","sample-password","phone").user)
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals("POST",second.method)
            assertEquals(first.body.readUtf8(),second.body.readUtf8())
            for (destination in listOf("/other/emby/login","https://other.example/emby/login")) {
                server.enqueue(redirect(destination))
                val failure = runCatching { Emby.login(base,"name","sample-password","phone") }.exceptionOrNull()
                assertEquals(307,(failure as ApiFailure).status)
            }
            assertEquals(4,server.requestCount)
        }
    }

    @Test fun catalogAndIdentityProbeCanFollowSameServiceRedirects() = runBlocking {
        MockWebServer().use { server ->
            val account = account(server)
            server.enqueue(redirect("/music/emby/Items?SortBy=Name"))
            server.enqueue(MockResponse().setBody("""{"Items":[]}"""))
            Emby(account).request("Users/uid/Items")
            server.takeRequest()
            assertEquals("sample-session",server.takeRequest().getHeader("X-Emby-Token"))
            server.enqueue(redirect("Public/"))
            server.enqueue(MockResponse().setBody("""{"Id":"same"}"""))
            assertEquals("same",LineTester().check(account).serverId)
            repeat(2) { assertNull(server.takeRequest().getHeader("X-Emby-Token")) }
        }
    }

    @Test fun mediaRangeSurvivesCdnRedirectWithoutReattachingSessionOnReturn() {
        MockWebServer().use { web ->
            MockWebServer().use { cdn ->
                val provider = Emby(account(web))
                web.enqueue(redirect(cdn.url("/file").toString()))
                cdn.enqueue(redirect(web.url("/music/emby/Audio/file").toString()))
                web.enqueue(MockResponse().setResponseCode(206).setBody("music"))
                val request = Request.Builder().url(provider.stream("id","session",0)).header("Range","bytes=5-9").build()
                Network.streamClient { provider.account }.newCall(request).execute().use {
                    assertEquals("music",it.body!!.string())
                }
                assertEquals("sample-session",web.takeRequest().getHeader("X-Emby-Token"))
                for (r in listOf(cdn.takeRequest(),web.takeRequest())) {
                    assertEquals("bytes=5-9",r.getHeader("Range"))
                    assertNull(r.getHeader("X-Emby-Token"))
                    assertNull(r.requestUrl!!.queryParameter("api_key"))
                }
            }
        }
    }

    @Test fun brokenOrUnsafeRedirectNeverOpensAFile() {
        MockWebServer().use { server ->
            for ((index,response) in listOf(MockResponse().setResponseCode(307),redirect("#loop"),
                redirect("file:///untrusted"),redirect("/files?api_key=sample-session"),redirect("/login")).withIndex()) {
                server.enqueue(response)
                val failure = runCatching { copyOriginal(download(server),0,{ error("unexpected file") }) { _,_ -> } }
                    .exceptionOrNull()
                assertEquals(307,(failure as ApiFailure).status)
                assertEquals(listOf("R01","R03","R01","R07","R06")[index] + " · HTTP 307",failure.issue.code)
                assertFalse(failure.userMessage().contains("sample-session"))
            }
            assertEquals(5,server.requestCount)
        }
    }

    @Test fun sixthRedirectStopsBeforeAnotherFileRequest() {
        MockWebServer().use { server ->
            repeat(6) { server.enqueue(redirect("/files/$it")) }
            val error = runCatching { download(server).execute().close() }.exceptionOrNull()
            assertEquals("R03 · HTTP 307",(error as ApiFailure).issue.code)
            assertEquals(6,server.requestCount)
        }
    }

    @Test fun rejectHttpsDowngradeBeforeConnecting() {
        var attempts = 0
        val client = Network.download.newBuilder().addInterceptor { chain ->
            check(++attempts == 1)
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(307).message("Temporary Redirect").header("Location","http://music.example/file")
                .body("".toResponseBody()).build()
        }.build()
        val request = Request.Builder().url("https://music.example/emby/Items/id/Download").build()
        val error = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
        assertEquals("R02 · HTTP 307",(error as ApiFailure).issue.code)
        assertEquals(1,attempts)
    }

    @Test fun redirectedDenialAndHtmlAreNeverSavedAsAudio() {
        MockWebServer().use { server ->
            for (response in listOf(MockResponse().setResponseCode(403),MockResponse().setBody("<html>"))) {
                server.enqueue(redirect("/files"))
                server.enqueue(response)
                val failure = runCatching { copyOriginal(download(server),0,{ error("unexpected file") }) { _,_ -> } }
                assertTrue(failure.exceptionOrNull() is ApiFailure)
            }
            assertEquals(4,server.requestCount)
        }
    }
}
