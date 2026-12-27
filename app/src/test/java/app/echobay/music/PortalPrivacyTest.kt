package app.echobay.music

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PortalPrivacyTest {
    @Test fun externalPlaybackInfoCannotReuseLoginButIndependentSignaturesRemainValid() {
        MockWebServer().use { origin ->
            val account = Account(origin.url("/").toString(),"demo","user",UUID.randomUUID().toString(),"device",usePortal = true)
            // Only parse these destinations. No external connection is made.
            val rows = JSONArray()
            for (url in listOf("https://cdn.invalid/music?key=" + account.token,
                    "https://cdn.invalid/music?signature=independent","/local")) {
                rows.put(JSONObject().put("Path",url))
            }
            origin.enqueue(MockResponse().setBody(JSONObject().put("MediaSources",rows).toString()))
            val choices = portalStreams(account,"ep_1",Network.api)
            assertEquals(2,choices.size)
            assertTrue(choices.none { it.toString().contains(account.token) })
            assertTrue(choices.any { it.queryParameter("signature") == "independent" })
            assertTrue(choices.any { it.encodedPath == "/local" })
        }
    }

    @Test fun gatewayRedirectCannotCarryLoginAcrossPortsAndFallbackStillWorks() {
        MockWebServer().use { origin ->
            MockWebServer().use { cdn ->
                val account = Account(origin.url("/").toString(),"demo","user",UUID.randomUUID().toString(),"device",usePortal = true)
                origin.enqueue(MockResponse().setBody("""{"MediaSources":[{"Path":"/first"},{"Path":"/second"}]}"""))
                origin.enqueue(MockResponse().setResponseCode(302)
                    .setHeader("Location",cdn.url("/media").newBuilder().addQueryParameter("key",account.token).build()))
                origin.enqueue(MockResponse().setResponseCode(302)
                    .setHeader("Location",cdn.url("/media?signature=independent")))
                cdn.enqueue(MockResponse().setBody("audio"))
                val url = Emby(account).stream("ep_1","session",0)
                val call = Network.streamClient { account }.newCall(Request.Builder().url(url).header("Range","bytes=0-").build())
                call.execute().use { assertTrue(it.isSuccessful) }
                assertEquals(1,cdn.requestCount)
                val request = cdn.takeRequest()
                assertTrue(request.requestUrl?.queryParameter("signature") == "independent")
                assertTrue(request.getHeader("X-Emby-Token") == null)
                assertEquals("bytes=0-",request.getHeader("Range"))
            }
        }
    }
}
