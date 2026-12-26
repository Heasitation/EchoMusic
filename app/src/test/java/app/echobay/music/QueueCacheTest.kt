@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueCacheTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    @Test fun shortResponsesCannotMasqueradeAsFullAudioFiles() {
        val full = DataSpec(Uri.parse("https://example.org/file"))
        val range = full.subrange(1024,2048)
        assertEquals(4096L,resourceSize(full,4096L,emptyMap()))
        assertEquals(0L,resourceSize(range,2048L,emptyMap()))
        assertEquals(0L,resourceSize(full,2048L,mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl"))))
        assertEquals(8192L,resourceSize(range,2048L,mapOf("content-range" to listOf("bytes 1024-3071/8192"))))
    }

    @Test fun cacheReusedAndSeparatedByAccount() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val cache = app.buffer
            cache.configure(BufferOptions(16,true))
            val uri = Uri.parse(web.url("/emby/Audio/id/universal?PlaySessionId=1").toString())
            web.enqueue(MockResponse().setBody("first").setHeader("Content-Type","audio/mpeg"))
            web.enqueue(MockResponse().setBody("other").setHeader("Content-Type","audio/mpeg"))
            assertEquals(5L,cache.buffer("one",uri))
            fun read(owner: String): String {
                val source = cache.playback { owner }.createDataSource()
                try {
                    source.open(DataSpec(uri))
                    val data = ByteArray(5)
                    assertEquals(5,source.read(data,0,5))
                    return String(data)
                } finally { source.close() }
            }
            assertEquals("first",read("one"))
            assertEquals(1,web.requestCount)
            assertEquals("other",read("two"))
            assertEquals(2,web.requestCount)
            val hls = Uri.parse(web.url("/emby/Audio/id/master.m3u8").toString())
            web.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\nindex.m3u8\n"))
            web.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nfirst.ts\n#EXT-X-ENDLIST\n"))
            web.enqueue(MockResponse().setBody("music"))
            assertEquals(5L,cache.buffer("one",hls))
            assertEquals(5,web.requestCount)
            web.enqueue(MockResponse().setBody(Buffer().write(ByteArray(3*1024*1024))))
            val huge = Uri.parse(web.url("/emby/Audio/large/universal").toString())
            assertEquals(2097152L,cache.buffer("one",huge,capacity = 4 * MB))
            cache.measure()
            assertTrue(cache.state.value.bytes in 2097152L..2097252L)
            cache.clear(null)
            assertEquals(0L,cache.state.value.bytes)
            cache.configure(BufferOptions(0,true))
            assertEquals(0L,cache.buffer("one",uri))
            assertEquals(6,web.requestCount)
        }
    }

    @Test fun seamlessContinuationAndSeek() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val cache = app.buffer
            cache.configure(BufferOptions(16,true))
            val uri = Uri.parse(web.url("/song").toString())
            val bytes = ByteArray(180000) { i -> (i % 199).toByte() }
            val cut = 80000
            web.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            web.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 80000-179999/180000")
                .setBody(Buffer().write(bytes,cut,bytes.size-cut)))
            assertEquals(cut.toLong(),cache.buffer("one",uri,capacity = cut*2L))
            val source = cache.playback { "one" }.createDataSource()
            assertEquals(bytes.size.toLong(),source.open(DataSpec(uri)))
            val joined = ByteArray(bytes.size)
            var pos = 0
            while (pos < joined.size) {
                val n = source.read(joined,pos,joined.size-pos)
                assertTrue(n > 0)
                pos += n
            }
            source.close()
            assertArrayEquals(bytes,joined)
            web.takeRequest()
            assertEquals("bytes=80000-",web.takeRequest().getHeader("Range"))
            val seek = DataSpec.Builder().setUri(uri).setPosition(100).setLength(7).build()
            assertEquals(7L,source.open(seek))
            val buffer = ByteArray(7)
            assertEquals(7,source.read(buffer,0,7))
            assertArrayEquals(bytes.copyOfRange(100,107),buffer)
            assertEquals(-1,source.read(buffer,0,7))
            source.close()
            assertEquals(2,web.requestCount)
            cache.pressure()
            assertEquals(0L,cache.state.value.bytes)
            assertEquals(0,cache.state.value.limitMb)
        }
    }

    @Test fun capacityTracksFreeMemory() {
        assertEquals(48,safeBudget(-1,256*MB,180*MB,1024*MB,false))
        assertEquals(8,safeBudget(-1,256*MB,30*MB,512*MB,false))
        assertEquals(16,safeBudget(16,512*MB,320*MB,2048*MB,false))
        assertEquals(0,safeBudget(64,512*MB,320*MB,2048*MB,true))
    }

    @Test fun fourGigabyteBudgetAndStorageReserve() {
        val limit = 4_294_967_296L
        assertEquals(limit,storageBudget(4096,10_000L * MB,0))
        assertEquals(512L * MB,storageBudget(4096,1024L * MB,0))
        assertEquals(0L,storageBudget(4096,486L * MB,0))
        assertEquals(9L,storageBudget(4096,2048L * MB,limit-9))
        assertEquals(0L,storageBudget(4096,2048L * MB,limit))
        assertEquals("4 GB",capacityLabel(4096))
    }

    @Test fun seekPastTwoGigabytesInSparseFile() {
        val file = java.io.File.createTempFile("sparse",".pcm",app.cacheDir)
        val end = 4096 * MB
        val uri = Uri.parse("https://example.org/track")
        val source = MemoryAudioSource(androidx.media3.datasource.ByteArrayDataSource(byteArrayOf(0))) {
            AudioPrefix(emptyList(),end,end,file)
        }
        try {
            java.io.RandomAccessFile(file,"rw").use {
                it.seek(end-4)
                it.write(byteArrayOf(7,8,9,10))
            }
            assertEquals(4L,source.open(DataSpec.Builder().setUri(uri).setPosition(end-4).build()))
            val target = ByteArray(4)
            assertEquals(4,source.read(target,0,4))
            assertArrayEquals(byteArrayOf(7,8,9,10),target)
            assertEquals(-1,source.read(target,0,4))
        } finally {
            source.close()
            file.delete()
        }
    }

    @Test fun diskPrefixContinuationEvictionAndClearing() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val cache = app.buffer
            cache.configure(BufferOptions(4096,true))
            assertEquals(4096,cache.state.value.limitMb)
            val uri = Uri.parse(web.url("/emby/Audio/id/universal").toString())
            val size = 160000
            val cut = 80000
            val bytes = ByteArray(size) { i -> (i % 181).toByte() }
            web.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            web.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 80000-159999/160000")
                .setBody(Buffer().write(bytes,cut,size-cut)))
            assertEquals(cut.toLong(),cache.buffer("user",uri,capacity = 2L*cut))
            val dir = java.io.File(app.cacheDir,"pending-audio")
            val stored = dir.listFiles()!!.single()
            assertEquals(cut.toLong(),stored.length())
            val source = cache.playback { "user" }.createDataSource()
            assertEquals(size.toLong(),source.open(DataSpec(uri)))
            val joined = ByteArray(size)
            var n = 0
            while (n < size) {
                val more = source.read(joined,n,size-n)
                assertTrue(more > 0)
                n += more
            }
            source.close()
            assertArrayEquals(bytes,joined)
            web.takeRequest()
            assertEquals("bytes=80000-",web.takeRequest().getHeader("Range"))
            stored.delete()
            web.enqueue(MockResponse().setBody("live"))
            assertEquals(4L,source.open(DataSpec(uri)))
            source.close()
            web.enqueue(MockResponse().setBody("next"))
            val other = Uri.parse(web.url("/next").toString())
            assertEquals(4L,cache.buffer("user",other))
            cache.clear(null)
            assertEquals(0L,cache.state.value.bytes)
            withTimeout(5000) { while (dir.listFiles()!!.isNotEmpty()) delay(20) }
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test fun prefetchRequiresHeadroomAndOnlyImmediateNetworkSuccessor() {
        assertFalse(canWarmNext(true,true,30_000,80_000))
        assertFalse(canWarmNext(false,false,30_000,80_000))
        assertFalse(canWarmNext(true,false,8_000,80_000))
        assertFalse(canWarmNext(true,false,2_000,2_000))
        assertTrue(canWarmNext(true,false,8_000,8_000))
        assertTrue(canWarmNext(true,false,12_000,80_000))
        assertEquals(128 * 1024L,BufferOptions(4096,false).prefixBytes(true))
        assertEquals(768 * 1024L,BufferOptions(4096,true).prefixBytes(false))
    }

    @Test fun boundedRangeRejoinsAtExactByteAfterPartialHit() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val cache = QueueCache(app)
            cache.configure(BufferOptions(4096,true))
            val uri = Uri.parse(web.url("/next").toString())
            val item = PendingAudio("session",uri)
            web.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 0-3/8").setBody("abcd"))
            web.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 4-7/8").setBody("efgh"))
            assertEquals(4L,cache.warm("a",item,4))
            assertEquals("bytes=0-3",web.takeRequest().getHeader("Range"))
            val reader = cache.playback { "a" }.createDataSource()
            try {
                assertEquals(8L,reader.open(DataSpec(uri)))
                val data = ByteArray(8)
                assertEquals(4,reader.read(data,0,8))
                assertEquals(4,reader.read(data,4,4))
                assertEquals("abcdefgh",String(data))
                assertEquals("bytes=4-",web.takeRequest().getHeader("Range"))
            } finally { reader.close(); cache.clear(null) }
        }
    }

    @Test fun cancellingBlockedFetchReleasesQueueForReplacement() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val cache = QueueCache(app)
            cache.configure(BufferOptions(16,true))
            web.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val uri = Uri.parse(web.url("/slow").toString())
            val fetch = launch { cache.warm("a",PendingAudio("old",uri),1024) }
            withTimeout(3000) { while (web.requestCount == 0) delay(10) }
            withTimeout(2500) { fetch.cancelAndJoin() }
            assertEquals(0,cache.state.value.bytes)
            web.enqueue(MockResponse().setBody("new"))
            val next = PendingAudio("new",Uri.parse(web.url("/new").toString()))
            assertEquals(3L,cache.warm("a",next,1024))
        }
    }

    @Test fun onlyNetworkItemsCanBePrefetched() {
        val server = Emby(Account("https://example.org","u","u","sample","d"))
        val phone = localSource(app)
        val item = Entry("42","name","artist","",null,200000,false,"","Audio",1)
        val remote = server.media(item,0)
        val local = phone.media(item,0)
        val file = remote.buildUpon().setUri("file:///music/demo.flac").build()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItems(listOf(local, local, file, remote))
            assertTrue(upcoming(player,1).isEmpty())
            assertEquals(listOf(remote.localConfiguration!!.uri), upcoming(player,3).map { it.uri })
            assertFalse(file.isNetworkAudio)
            fun withoutUri(media: androidx.media3.common.MediaItem) =
                androidx.media3.common.MediaItem.Builder().setMediaMetadata(media.mediaMetadata).build()
            assertFalse(withoutUri(local).isNetworkAudio)
            assertTrue(withoutUri(remote).isNetworkAudio)
            assertFalse(androidx.media3.common.MediaItem.EMPTY.isNetworkAudio)
        } finally { player.release() }
    }

    @Test fun followsPlayOrder() {
        val player = ExoPlayer.Builder(app).build()
        val api = Emby(Account("https://example.org","u","u","sample","d"))
        val items = (1..5).map { api.media(Entry("$it","name","artist","",null,10,false,"","Audio",1),0) }
        try {
            player.setMediaItems(items,3,0)
            assertEquals(1,upcoming(player,2).size)
            player.repeatMode = Player.REPEAT_MODE_ALL
            assertEquals(listOf("5","1"),upcoming(player,2).map { it.uri.pathSegments[2] })
            player.shuffleModeEnabled = true
            val shuffled = upcoming(player,3)
            assertEquals(player.nextMediaItemIndex+1,shuffled.first().uri.pathSegments[2].toInt())
            assertEquals(3,shuffled.distinct().size)
            player.repeatMode = Player.REPEAT_MODE_ONE
            assertTrue(upcoming(player,2).isEmpty())
        } finally { player.release() }
    }
}
