package app.echobay.music

import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PortalScaleTest {
    private fun row(id: Int) =
        """{"id":$id,"category":"MUSIC","sources":[{"id":${2*id},"name":"Track A$id"},{"id":${2*id+1},"name":"Track B$id"}]}"""

    @Test fun partialPageOverlapCannotPublishAnIncompleteIndex() = runBlocking {
        val folder = Files.createTempDirectory("cc-overlap").toFile()
        try {
            val store = LibraryCache(folder) { SecretKeySpec(ByteArray(32),"AES") }
            MockWebServer().use { web ->
                val server = Emby(Account(web.url("/").toString(),"demo","u","test","phone",usePortal = true))
                fun page(a: Int,b: Int,more: Boolean) = web.enqueue(MockResponse().setBody(
                    """{"items":[${row(a)},${row(b)}],"totalCount":4,"hasMore":$more}"""))
                page(1,2,true)
                page(2,4,false)
                web.enqueue(MockResponse().setBody("""{"items":[],"hasMore":false}"""))
                val end = server.scanLibrary(false,store).toList().last()
                assertNotNull("Four slots but only three distinct directories",end.problem)
                assertNull(store.readIndex(server.libraryCacheKey))
            }
        } finally { folder.deleteRecursively() }
    }
}
