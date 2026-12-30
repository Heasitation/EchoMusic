@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import java.io.EOFException
import java.net.ProtocolException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PlaybackRangeTest {
    private val cache get() = QueueCache(ApplicationProvider.getApplicationContext<TideApp>())
    private val bytes = ByteArray(180000) { (it % 199).toByte() }
    private val cut = bytes.size / 2
    private val seek = bytes.size / 3

    private fun part(start: Int, end: Int, chunked: Boolean = false): MockResponse {
        val body = Buffer().write(bytes,start,end-start)
        return MockResponse().setResponseCode(206)
            .setHeader("Content-Range","bytes $start-${end-1}/${bytes.size}")
            .apply { if (chunked) setChunkedBody(body,4096) else setBody(body) }
    }

    private fun DataSource.fetch(spec: DataSpec, expectedLength: Long): ByteArray = try {
        assertEquals(expectedLength,open(spec))
        DataSourceUtil.readToEnd(this)
    } finally { close() }

    @Test fun seekInChunkedPrefixStaysLocalUntilItNeedsTheNextRange() = runBlocking {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString()))
            val queue = cache
            queue.configure(BufferOptions(4096,true))
            web.enqueue(part(0,cut,chunked = true))
            assertEquals(cut.toLong(),queue.warm("one",PendingAudio("song",spec.uri),cut+1024L))
            val source = queue.playback { "one" }.createDataSource()
            for (offset in listOf(seek,100,seek+500)) {
                assertArrayEquals(bytes.copyOfRange(offset,offset+256),
                    source.fetch(spec.subrange(offset.toLong(),256),256))
            }
            assertEquals(1,web.requestCount)
            web.enqueue(part(cut,120000))
            web.enqueue(part(120000,bytes.size))
            val tail = source.fetch(spec.subrange(seek.toLong()),(bytes.size-seek).toLong())
            assertArrayEquals(bytes.copyOfRange(seek,bytes.size),tail)
            assertEquals(3,web.requestCount)
            web.takeRequest()
            assertEquals("bytes=$cut-",web.takeRequest().getHeader("Range"))
            assertEquals("bytes=120000-",web.takeRequest().getHeader("Range"))
        }
    }

    @Test fun seekWithoutPrefixResumesOnlyToTheRequestedEnd() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString())).subrange(seek.toLong(),40000)
            val source = cache.playback { "one" }.createDataSource()
            web.enqueue(part(seek,cut))
            web.enqueue(part(cut,100000))
            assertArrayEquals(bytes.copyOfRange(seek,100000),source.fetch(spec,40000))
            assertEquals(2,web.requestCount)
            assertEquals("bytes=$seek-99999",web.takeRequest().getHeader("Range"))
            assertEquals("bytes=$cut-99999",web.takeRequest().getHeader("Range"))
        }
    }

    @Test fun anUnknownTotalIsNotAnEarlyEof() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString())).subrange(seek.toLong())
            val source = cache.playback { "one" }.createDataSource()
            web.enqueue(part(seek,cut).setHeader("Content-Range","bytes $seek-${cut-1}/*"))
            web.enqueue(part(cut,bytes.size,true).setHeader("Content-Range","bytes $cut-${bytes.lastIndex}/*"))
            web.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range","bytes */${bytes.size}"))
            assertArrayEquals(bytes.copyOfRange(seek,bytes.size),source.fetch(spec,-1))
            assertEquals(3,web.requestCount)
        }
    }

    @Test fun aChangedLengthCannotEndOrExtendAnExistingStream() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString())).subrange(seek.toLong())
            val source = cache.playback { "one" }.createDataSource()
            for (next in listOf(
                part(cut,bytes.size).setHeader("Content-Range","bytes $cut-${bytes.lastIndex}/${bytes.size+1}"),
                MockResponse().setResponseCode(416).setHeader("Content-Range","bytes */$cut")
            )) {
                web.enqueue(part(seek,cut))
                web.enqueue(next)
                assertThrows(ProtocolException::class.java) { source.fetch(spec,(bytes.size-seek).toLong()) }
            }
        }
    }

    @Test fun repeatedTinyRangesFailBeforeARequestStormAndResetOnSeek() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString()))
            val source = cache.playback { "one" }.createDataSource()
            repeat(8) { web.enqueue(part(it,it+1)) }
            web.enqueue(part(8,bytes.size))
            assertThrows(ProtocolException::class.java) { source.fetch(spec,bytes.size.toLong()) }
            assertEquals(8,web.requestCount)
            assertArrayEquals(bytes.copyOfRange(8,bytes.size),source.fetch(spec.subrange(8),bytes.size-8L))
            // A legitimately tiny bounded request must not be rejected.
            web.enqueue(part(0,1))
            web.enqueue(part(1,3))
            assertArrayEquals(bytes.copyOfRange(0,3),source.fetch(spec.subrange(0,3),3))
        }
    }

    @Test fun redirectedRangesUseTheOriginalRouteForEverySlice() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/emby/Audio/1/stream").toString())).subrange(seek.toLong())
            val source = cache.playback { "one" }.createDataSource()
            web.enqueue(MockResponse().setResponseCode(302).setHeader("Location","/first"))
            web.enqueue(part(seek,cut))
            web.enqueue(MockResponse().setResponseCode(302).setHeader("Location","/next"))
            web.enqueue(part(cut,bytes.size))
            assertArrayEquals(bytes.copyOfRange(seek,bytes.size),source.fetch(spec,(bytes.size-seek).toLong()))
            assertEquals(4,web.requestCount)
            for ((start,path) in listOf(seek to "/first",cut to "/next")) {
                assertEquals("/emby/Audio/1/stream",web.takeRequest().path)
                val request = web.takeRequest()
                assertEquals(path,request.path)
                assertEquals("bytes=$start-",request.getHeader("Range"))
            }
        }
    }

    @Test fun mismatchedAndTruncatedRangesFailBeforeFalseEofAndCanBeRetried() {
        MockWebServer().use { web ->
            val spec = DataSpec(Uri.parse(web.url("/song").toString())).subrange(seek.toLong())
            val source = cache.playback { "one" }.createDataSource()
            val remaining = (bytes.size-seek).toLong()
            web.enqueue(part(0,bytes.size))
            assertThrows(ProtocolException::class.java) { source.fetch(spec,remaining) }
            web.enqueue(part(seek,cut,chunked = true)
                .setHeader("Content-Range","bytes $seek-${bytes.lastIndex}/${bytes.size}"))
            assertThrows(EOFException::class.java) { source.fetch(spec,remaining) }
            // A 200 from a server ignoring Range is already skipped by Media3.
            web.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            assertArrayEquals(bytes.copyOfRange(seek,bytes.size),source.fetch(spec,remaining))
            assertEquals(3,web.requestCount)
        }
    }
}
