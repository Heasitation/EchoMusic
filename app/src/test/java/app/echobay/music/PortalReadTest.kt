package app.echobay.music

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class PortalReadTest {
    private val empty = """{"items":[],"hasMore":false}"""
    private fun account(web: MockWebServer) =
        Account(web.url("/").toString(),"test","u","synthetic","device",usePortal = true)

    @Test fun homeAndProbeShareOnlyWhileInFlight() = runBlocking {
        MockWebServer().use { web ->
            val api = Emby(account(web))
            web.enqueue(MockResponse().setBody(empty).setBodyDelay(500,TimeUnit.MILLISECONDS))
            web.enqueue(MockResponse().setResponseCode(503))
            web.enqueue(MockResponse().setBody(empty))
            val home = async(start = CoroutineStart.UNDISPATCHED) { api.portal.load(Query(Kind.RECENT),0,50) }
            val probe = async(start = CoroutineStart.UNDISPATCHED) { api.portal.resources() }
            assertTrue(home.await().items.isEmpty())
            assertEquals(0L,probe.await().songs)
            assertEquals(1,web.requestCount)
            assertTrue(runCatching { api.portal.resources() }.exceptionOrNull() is ApiFailure)
            assertEquals(0L,api.portal.resources().songs)
            assertEquals(3,web.requestCount)
        }
    }

    @Test fun onlyLastReaderCancelsSocket() = runBlocking {
        MockWebServer().use { web ->
            val http = OkHttpClient()
            val api = Emby(account(web),http)
            web.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            web.enqueue(MockResponse().setBody(empty))
            val home = launch(start = CoroutineStart.UNDISPATCHED) { api.portal.load(Query(Kind.RECENT),0,50) }
            assertNotNull(web.takeRequest(4,TimeUnit.SECONDS))
            val probe = async(start = CoroutineStart.UNDISPATCHED) { api.portal.resources() }
            home.cancelAndJoin()
            assertTrue(probe.isActive)
            assertFalse(http.dispatcher.runningCalls().single().isCanceled())
            probe.cancelAndJoin()
            withTimeout(4000) { while (http.dispatcher.runningCallsCount() != 0) delay(10) }
            assertEquals(0L,api.portal.resources().songs)
            assertEquals(2,web.requestCount)
        }
    }

    @Test fun manualRequestsAndChangedOwnersBypassBlockedProbe() = runBlocking {
        MockWebServer().use { web ->
            val source = account(web)
            val api = Emby(source)
            web.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            repeat(4) { web.enqueue(MockResponse().setBody(empty)) }
            val probe = launch(start = CoroutineStart.UNDISPATCHED) { api.portal.resources() }
            try {
                assertNotNull(web.takeRequest(4,TimeUnit.SECONDS))
                withTimeout(5000) {
                    api.portal.resources(fresh = true)
                    api.portal.load(Query(Kind.RECENT),0,50,fresh = true)
                    Emby(source.copy(user = "other")).portal.resources()
                    api.applyLines(ServerLines(selected = web.url("/other").toString()))
                    api.portal.resources()
                }
                assertEquals(5,web.requestCount)
            } finally { probe.cancelAndJoin() }
        }
    }
}
