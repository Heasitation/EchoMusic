package app.echobay.music

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class ScanPersistenceTest {
    private val key = SecretKeySpec(ByteArray(32) { 7 },"AES")
    private fun store(folder: File) = LibraryCache(File(folder,"cache"),File(folder,"files")) { key }
    private fun server(web: MockWebServer, name: String = "u", portal: Boolean = false) =
        Emby(Account(web.url("/").toString(),name,name,"test","phone",usePortal = portal))
    private fun song(id: String) = """{"Type":"Audio","Id":"$id","Name":"Song $id"}"""
    private fun page(rows: String) = MockResponse().setBody("""{"Items":[$rows]}""")
    private fun checkScan(body: suspend (File,MockWebServer) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("music-test").toFile()
        try {
            MockWebServer().use { web -> web.start(); body(directory,web) }
        } finally { directory.deleteRecursively() }
    }

    @Test fun rawOffsetsResumeAfterFailureAndCompletedLibraryOpensWithoutRequests() = checkScan { dir,web ->
        val starts = CopyOnWriteArrayList<Int>()
        val fail = AtomicBoolean(true)
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val start = request.requestUrl!!.queryParameter("StartIndex")!!.toInt()
                starts.add(start)
                return when (start) {
                    0 -> page(song("one") + """,{"Id":"movie","Type":"Movie"}""")
                    2 -> page(song("two"))
                    3 -> if (fail.get()) MockResponse().setResponseCode(503) else page(song("three"))
                    else -> page("")
                }
            }
        }
        val api = server(web)
        val events = api.scanLibrary(false,store(dir)).toList()
        assertNotNull(events.last().problem)
        assertTrue(events.last().pending)
        assertNull(store(dir).readIndex(api.libraryCacheKey))
        assertFalse(dir.walk().filter { it.isFile }.any { it.readText().contains("Song one") })
        assertFalse(store(dir).journal(server(web,"other").libraryCacheKey).pending())
        fail.set(false)
        starts.clear()
        val done = server(web).scanLibrary(false,store(dir)).toList()
        assertEquals(listOf(2,3,4),starts.toList())
        assertEquals(listOf("one","two","three"),done.flatMap { it.rows }.map { it.id })
        assertTrue(done.last().savedAt > 0)
        assertFalse(done.last().pending)
        File(dir,"cache").deleteRecursively()
        val count = web.requestCount
        val restored = server(web).scanLibrary(false,store(dir)).toList()
        assertEquals(done.flatMap { it.rows },restored.flatMap { it.rows })
        assertEquals(done.last().savedAt,restored.last().savedAt)
        assertEquals(count,web.requestCount)
    }

    @Test fun portalResumesAtDirectoryBoundaryWithoutReopeningDetails() = checkScan { dir,web ->
        fun catalog(id: Int,more: Boolean) = MockResponse().setBody(
            """{"items":[{"id":$id}],"hasMore":$more,"totalCount":3}""")
        fun details(id: Int) = MockResponse().setBody(
            """{"item":{"id":$id,"sources":[{"id":$id,"name":"A"},{"id":1$id,"name":"B"}]}}""")
        for (id in 1..2) { web.enqueue(catalog(id,true)); web.enqueue(details(id)) }
        web.enqueue(MockResponse().setResponseCode(503))
        assertTrue(server(web,portal=true).scanLibrary(true,store(dir)).toList().last().pending)
        repeat(5) { web.takeRequest() }
        web.enqueue(catalog(2,true))
        web.enqueue(catalog(3,false))
        web.enqueue(details(3))
        val events = server(web,portal=true).scanLibrary(false,store(dir)).toList()
        assertNull(events.last().problem)
        assertEquals("2",web.takeRequest().requestUrl!!.queryParameter("page"))
        assertEquals("3",web.takeRequest().requestUrl!!.queryParameter("page"))
        assertEquals("/api/user/media/3",web.takeRequest().requestUrl!!.encodedPath)
        assertEquals(listOf("ep_1","ep_11","ep_2","ep_12","ep_3","ep_13"),events.flatMap { it.rows }.map { it.id })
    }

    @Test fun staleBoundaryAndCorruptCheckpointFallBackToFreshPages() = checkScan { dir,web ->
        val cache = store(dir)
        val api = server(web)
        val journal = cache.journal(api.libraryCacheKey)
        val scope = "emby:false:false:"
        journal.append(scope,0,ScanChunk(listOf("old"),emptyList(),1,400))
        web.enqueue(page(song("new")))
        web.enqueue(page(song("new")))
        web.enqueue(page(""))
        assertEquals("new",api.scanLibrary(false,cache).toList().flatMap { it.rows }.single().id)
        journal.append(scope,0,ScanChunk(listOf("bad"),emptyList(),1,400))
        dir.walk().single { it.extension == "page" }.appendBytes(byteArrayOf(1))
        assertTrue(journal.restore(scope).isEmpty())
        assertFalse(journal.pending())
        assertEquals("new",cache.readIndex(api.libraryCacheKey)!!.single().id)
        cache.discard(api.libraryCacheKey)
        assertNull(cache.readIndex(api.libraryCacheKey))
    }

    @Test fun aggregateImportsOldEncryptedIndexAndReusesEachAccountSeparately() = checkScan { dir,web ->
        val first = server(web,"a")
        val second = server(web,"b")
        val api = combine(listOf(first,second))
        val song = Entry("id","track","artist","album",null,1,false,"","Audio",0)
        val legacy = LibraryCache(File(dir,"cache")) { key }
        val rows = api.leaves.map { it.scoped(song) }
        assertTrue(legacy.writeIndex(api.libraryCacheKey,rows))
        val restored = api.scanLibrary(false,store(dir)).toList()
        assertEquals(rows.toSet(),restored.flatMap { it.rows }.toSet())
        assertEquals(song,first.scanLibrary(false,store(dir)).toList().single().rows.single())
        assertEquals(0,web.requestCount)
        web.enqueue(page(song("fresh")))
        web.enqueue(page(""))
        val updated = combine(listOf(second,first)).scanLibrary(false,store(dir),setOf(second.tag)).toList()
        assertEquals(setOf(first.tag + ":id",second.tag + ":fresh"),updated.flatMap { it.rows }.map { it.id }.toSet())
        assertEquals(2,web.requestCount)
    }

    @Test fun interruptedUpdateKeepsPreviousCompleteListUntilResumeSucceeds() = checkScan { dir,web ->
        val api = server(web)
        val cache = store(dir)
        web.enqueue(page(song("original")))
        web.enqueue(page(""))
        api.scanLibrary(false,cache).toList()
        web.enqueue(page(song("a")))
        web.enqueue(page(song("b")))
        web.enqueue(MockResponse().setResponseCode(503))
        val refresh = setOf(api.tag)
        assertNotNull(api.scanLibrary(false,cache,refresh).toList().last().problem)
        val reopening = server(web).scanLibrary(false,store(dir)).toList().single()
        assertTrue(reopening.pending)
        assertEquals("original",reopening.rows.single().id)
        assertEquals(5,web.requestCount)
        web.enqueue(page(song("b")))
        web.enqueue(page(song("c")))
        web.enqueue(page(""))
        val resumed = server(web).scanLibrary(false,store(dir),refresh).toList()
        assertFalse(resumed.last().pending)
        assertEquals(listOf("a","b","c"),resumed.flatMap { it.rows }.map { it.id })
        assertEquals(listOf("a","b","c"),cache.readIndex(api.libraryCacheKey)!!.map { it.id })
    }
}
