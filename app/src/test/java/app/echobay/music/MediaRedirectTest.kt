package app.echobay.music

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MediaRedirectTest {
    private val owner = Account("https://music.invalid/music","demo","user",UUID.randomUUID().toString(),"device")

    // Simulate the HTTPS response after routing, without changing certificate validation.
    // Only the local HTTP media server receives a real network request.
    private fun OkHttpClient.redirects(location: (Request) -> String) = newBuilder().addInterceptor { chain ->
        val request = chain.request()
        if (request.url.isHttps) {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location",location(request))
                .body("".toResponseBody()).build()
        } else {
            check(request.url.host == "localhost")
            chain.proceed(request)
        }
    }.build()

    @Test fun playbackFollowsHttpCdnForInitialReadAndSeekWithoutServiceCredentials() {
        MockWebServer().use { cdn ->
            val path = "/audio?signature=a%2Bb%3D&expires=123"
            val client = Network.streamClient { owner }.redirects { request ->
                assertTrue(request.header("X-Emby-Token") == owner.token)
                if (request.url.encodedPath.endsWith("/universal")) "/music/emby/Audio/id/stream"
                else cdn.url(path).toString()
            }
            for ((quality,offset) in listOf(AUTO_QUALITY to 0,DIRECT_QUALITY to 4096)) {
                cdn.enqueue(MockResponse().setResponseCode(206).setBody("audio"))
                val request = Request.Builder().url(Emby(owner).stream("id","session",quality))
                    .header("Range","bytes=$offset-").header("If-Range","etag")
                    .header("Authorization","Bearer sample").header("Cookie","session=sample")
                    .header("X-Emby-Device-Id",owner.device).build()
                client.newCall(request).execute().use { assertEquals(206,it.code) }
                val received = cdn.takeRequest()
                assertTrue(received.path == path)
                assertEquals("bytes=$offset-",received.getHeader("Range"))
                assertEquals("etag",received.getHeader("If-Range"))
                for (name in listOf("X-Emby-Token","Authorization","Cookie","X-Emby-Device-Id")) {
                    assertTrue(received.getHeader(name) == null)
                }
            }
        }
    }

    @Test fun portalPlaybackCanFollowAnHttpsGatewayToHttpWithoutLeakingLogin() {
        MockWebServer().use { source ->
            MockWebServer().use { cdn ->
                val portal = owner.copy(base = source.url("/").toString(),usePortal = true)
                val gateway = """{"MediaSources":[{"Path":"https://gateway.invalid/media"}]}"""
                val client = Network.streamClient { portal }.redirects {
                    assertTrue(it.header("X-Emby-Token") == null)
                    cdn.url("/part?signature=independent").toString()
                }
                source.enqueue(MockResponse().setBody(gateway))
                cdn.enqueue(MockResponse().setResponseCode(206).setBody("audio"))
                val request = Request.Builder().url(Emby(portal).stream("ep_1","session",0))
                    .header("Range","bytes=128-").build()
                client.newCall(request).execute().use { assertEquals(206,it.code) }
                val received = cdn.takeRequest()
                assertEquals("bytes=128-",received.getHeader("Range"))
                assertTrue(received.getHeader("X-Emby-Token") == null)
                assertTrue(received.path == "/part?signature=independent")
            }
        }
    }

    @Test fun loopBackFromHttpToOriginalStreamStopsBeforeReopeningIt() {
        MockWebServer().use { cdn ->
            val audio = Emby(owner).stream("song","session",DIRECT_QUALITY)
            cdn.enqueue(MockResponse().setResponseCode(302).setHeader("Location",audio))
            var attempts = 0
            val client = Network.streamClient { owner }.redirects {
                attempts++
                cdn.url("/loop").toString()
            }
            val call = client.newCall(Request.Builder().url(audio).head().build())
            val failure = runCatching { call.execute().close() }.exceptionOrNull()
            assertEquals("R03 · HTTP 302",(failure as ApiFailure).issue.code)
            assertEquals(1,attempts)
            assertEquals(1,cdn.requestCount)
            assertEquals("HEAD",cdn.takeRequest().method)
        }
    }

    @Test fun downgradeIsLimitedToPlaybackAndStillRejectsEmbeddedCredentials() {
        MockWebServer().use { cdn ->
            val stream = Network.streamClient { owner }
            val audio = Emby(owner).stream("song","session",DIRECT_QUALITY)
            val target = cdn.url("/file")
            fun blocked(client: OkHttpClient, request: Request, url: String, code: String) {
                cdn.enqueue(MockResponse().setBody("unexpected"))
                val call = client.redirects { url }.newCall(request)
                val failure = runCatching { call.execute().close() }.exceptionOrNull()
                assertTrue(failure is ApiFailure)
                assertEquals("$code · HTTP 302",(failure as ApiFailure).issue.code)
            }
            val get = Request.Builder().url(audio).build()
            blocked(stream,get.newBuilder().post("".toRequestBody()).build(),target.toString(),"R02")
            blocked(stream,get,target.newBuilder().username("demo").build().toString(),"R02")
            blocked(stream,get,target.newBuilder().addQueryParameter("key",owner.token).build().toString(),"R07")
            blocked(stream,get.newBuilder().url(audio.newBuilder().addQueryParameter("api_key","alternate").build()).build(),
                target.newBuilder().addQueryParameter("key","alternate").build().toString(),"R07")
            blocked(stream,Request.Builder().url(owner.base+"/emby/Items/id/Images/Primary").build(),target.toString(),"R02")
            blocked(Network.api,get,target.toString(),"R02")
            blocked(Network.download,get,target.toString(),"R02")
            assertEquals(0,cdn.requestCount)
        }
    }
}
