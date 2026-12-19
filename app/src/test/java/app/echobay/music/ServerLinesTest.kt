package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerLinesTest {
    private val original = Account("https://music.example","name","user","test","device")
    private val extra = ServerLine("https://edge.example/path","家里",true)
    private val lines = ServerLines("same",listOf(extra),extra.url,true)

    @Test fun savedLinesStayWithOneAccountAndKeepTheLibraryKey() {
        val other = original.copy(user = "other")
        val saved = Profiles(listOf(other,original)).rename(original,"唱片").replaceLines(original,lines)
        val restored = Profiles.decode(saved.encode(),"device")
        assertEquals(saved,restored)
        assertEquals(other,restored.current)
        assertEquals(original.keyId,restored.saved.last().keyId)
        assertEquals(extra.url,restored.saved.last().endpoint)
        assertEquals("唱片",restored.title(original))
        assertEquals(ServerLines(),ServerLines.decode(null,original.base))
        assertNull(ServerLines.decode(lines.copy(extra = emptyList()).json(),original.base).selected)
        listOf("http://edge.example","https://u:p@edge.example","edge.example?q=1","music.example/emby").forEach {
            assertTrue(runCatching { lineAddress(it,original.base) }.isFailure)
        }
    }

    @Test fun offlineEditKeepsAccountAndNeverSelectsAnUncheckedAddress() {
        val renamed = original.copy(lines = original.editLine(original.defaultLine,original.base,"主站",false))
        val saved = renamed.copy(lines = renamed.editLine(null,extra.url,"备用",true))
        val restored = Profiles.decode(Profiles(listOf(saved)).encode(),original.device).current!!
        assertEquals(original.keyId,restored.keyId)
        assertEquals("主站",restored.currentLine.label)
        val edited = restored.editLine(restored.lines.extra.single(),"other.example","家里",false)
        assertEquals(listOf(ServerLine("https://other.example","家里")),edited.extra)
        assertNull(edited.selected)
        assertTrue(runCatching { restored.editLine(null,extra.url,"重复",false) }.isFailure)
        val active = original.copy(lines = lines)
        assertEquals(extra.url,active.editLine(extra,extra.url,"新名称",false).selected)
        assertNull(active.editLine(extra,"new.example","新地址",true).selected)
        assertEquals("默认线路",original.defaultLine.label)
    }

    @Test fun automaticChoiceOnlyComparesEquivalentMeasurements() {
        val a = LineCheck("same",80,6.0)
        val b = LineCheck("same",50,2.0)
        val invalid = LineCheck("other",1,20.0,"服务 ID 不一致")
        fun best(x: LineCheck,y: LineCheck) = LineReport("same",mapOf("A" to x,"B" to y,"C" to invalid)).best("B")
        assertEquals("A",best(a,b))
        assertEquals("B",LineReport("same",mapOf("A" to a,"B" to b)).best("A",excludeCurrent = true))
        assertEquals("B",best(a,b.copy(mbps = null)))
        assertEquals("B",best(b,b))
        assertNull(best(invalid,LineCheck(error = "连接失败")))
    }

    private fun identity(id: String = "same") = MockResponse().setBody("""{"Id":"$id"}""")
    private fun sample(size: Int) = MockResponse().setHeader("Content-Type","application/octet-stream")
        .setBody(Buffer().write(ByteArray(size)))

    @Test fun checkEndpointsWithoutSessionAndRejectIncompleteSamples() {
        MockWebServer().use { web ->
            val base = address(web.url("/").toString())
            val account = original.copy(base = base)
            web.enqueue(identity())
            web.enqueue(sample(262144))
            val report = runBlocking { LineTester().check(account,true) }
            assertEquals("same",report.serverId)
            assertTrue(report.results.getValue(base).mbps!! > 0)
            val requests = listOf(web.takeRequest(),web.takeRequest())
            assertEquals("/emby/System/Info/Public",requests[0].path)
            assertEquals("/emby/Playback/BitrateTest?Size=262144",requests[1].path)
            for (request in requests) {
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("X-Emby-Token"))
                assertNull(request.getHeader("X-Emby-Authorization"))
            }
            web.enqueue(identity())
            web.enqueue(sample(42))
            val result = runBlocking { LineTester().check(account,true) }.results.getValue(base)
            assertTrue(result.valid)
            assertNull(result.mbps)
            assertTrue(result.speedError!!.startsWith("L05"))
        }
    }

    @Test fun noSwitchToAnotherServerOrAnUnverifiedFallback() {
        MockWebServer().use { web ->
            val base = address(web.url("/").toString())
            val account = original.copy(base = base)
            web.enqueue(identity("different"))
            val tester = LineTester()
            val mismatch = runBlocking { tester.check(account.copy(lines = ServerLines("same")),true) }
            assertNull(mismatch.best(base))
            assertEquals("L03 · 服务 ID 不一致",mismatch.results.getValue(base).error)
            MockWebServer().use { proxy ->
                val line = extra.copy(url = address(proxy.url("/").toString()))
                val configured = account.copy(lines = ServerLines(extra = listOf(line)))
                fun check(id: String): String? {
                    web.enqueue(MockResponse().setResponseCode(503))
                    proxy.enqueue(identity())
                    val result = runBlocking { tester.check(configured.copy(lines = configured.lines.copy(serverId = id))) }
                    return result.best(base)
                }
                assertNull(check(""))
                assertEquals(line.url,check("same"))
            }
        }
    }

    @Test fun aRedirectCannotCarryTheSessionOutOfTheSelectedPath() {
        MockWebServer().use { web ->
            val line = extra.copy(url = address(web.url("/edge").toString()))
            val provider = Emby(original.copy(base = address(web.url("/primary").toString()),
                lines = ServerLines("same",listOf(line),line.url)))
            web.enqueue(MockResponse().setResponseCode(302).setHeader("Location",web.url("/external")))
            web.enqueue(MockResponse().setBody("audio"))
            Network.routedClient(provider::authFor).newCall(Request.Builder()
                .url(provider.stream("song","play",0)).build()).execute().close()
            assertEquals("test",web.takeRequest().getHeader("X-Emby-Token"))
            val external = web.takeRequest()
            assertNull(external.getHeader("X-Emby-Token"))
            assertEquals("/external",external.path)
        }
    }

    @Test fun queuedAudioAndApiFollowSelectedRouteWithoutChangingAccount() {
        MockWebServer().use { web ->
            val base = address(web.url("/primary").toString())
            val line = extra.copy(url = address(web.url("/edge").toString()))
            val provider = Emby(original.copy(base = base))
            val mix = combine(listOf(provider,Emby(original.copy(base = base,user = "other", token = "other"))))
            val queued = provider.mark(provider.stream("song","play",0))
            val client = Network.routedClient { mix.authFor(it) }
            provider.applyLines(ServerLines("same",listOf(line),line.url))
            web.enqueue(MockResponse().setBody("{}"))
            runBlocking { provider.request("Items") }
            assertEquals("/edge/emby/Items",web.takeRequest().path)
            for (route in listOf("edge","primary")) {
                web.enqueue(MockResponse().setBody("audio"))
                client.newCall(Request.Builder().url(queued).build()).execute().close()
                val request = web.takeRequest()
                assertEquals("/$route/emby/Audio/song/universal",request.requestUrl!!.encodedPath)
                assertNull(request.requestUrl!!.queryParameter(ROUTE))
                assertEquals("test",request.getHeader("X-Emby-Token"))
                provider.applyLines(ServerLines())
            }
        }
    }
}
