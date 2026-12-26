@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LargeLibraryTest {
    private val api = Emby(Account("https://music.example.org","test","u","sample","phone"))
    private val rows = List(20_000) { i ->
        val k = (i * 7919) % 20000
        Entry("$i","${'A'+ k%26}海风 $k","艺人 ${k%170}","专辑 ${k%800}",null,180000,false,"FLAC",
            "Audio",1,signal = TrackSignal("FLAC",900000,16,44100,2))
    }

    private class ListTimeline(private val items: List<MediaItem>) : Timeline() {
        override fun getWindowCount() = items.size
        override fun getPeriodCount() = items.size
        override fun getIndexOfPeriod(uid: Any) = uid as Int
        override fun getUidOfPeriod(index: Int): Any = index
        override fun getPeriod(index: Int, period: Period, setIds: Boolean) = period
        override fun getWindow(index: Int, window: Window, projection: Long) =
            window.also { it.mediaItem = items[index] }
    }

    @Test fun stagedQueueKeepsDuplicatesCursorAndShuffleAndRejectsStaleBuilds() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val actual = ExoPlayer.Builder(app).build()
        val player = object : ForwardingPlayer(actual) {
            override fun prepare() {}
            override fun play() {}
        }
        try {
            val songs = rows.take(601).toMutableList()
            songs[315] = songs[314]
            for (index in listOf(0,315,600)) {
                var initial = 0
                assertTrue(player.startQueue(api,songs,index,0,QueueMode.LOOP,3456,started = {
                    initial = player.mediaItemCount
                    assertEquals(songs[index].id,player.currentMediaItem?.mediaId)
                }))
                assertEquals(32,initial)
                assertEquals(index,player.currentMediaItemIndex)
                assertEquals(3456,player.currentPosition)
                assertEquals(Player.REPEAT_MODE_ALL,player.repeatMode)
                val queue = QueueRows(player.currentTimeline)
                assertEquals(songs.map { it.id },queue.map { it.id })
                assertNotEquals(queue.key(314),queue.key(315))
                assertSame(queue[315],queue[315])
                val archive = QueueRows(player.currentTimeline,cache = false)
                assertEquals(queue[315],archive[315])
                assertNotSame(archive[315],archive[315])
            }
            assertFalse(player.startQueue(api,songs,108,0,QueueMode.ORDER,started = {
                player.setMediaItem(api.media(rows.last(),0))
            }))
            assertEquals(1,player.mediaItemCount)
            assertEquals(rows.last().id,player.currentMediaItem?.mediaId)
            assertTrue(actual.startQueue(localSource(app),songs,315,0,QueueMode.RANDOM))
            val timeline = actual.currentTimeline
            assertEquals(315,timeline.getFirstWindowIndex(true))
            val visited = mutableSetOf<Int>()
            var current = 315
            while (current >= 0) {
                assertTrue(visited.add(current))
                current = timeline.getNextWindowIndex(current,Player.REPEAT_MODE_OFF,true)
            }
            assertEquals(songs.size,visited.size)
        } finally { actual.release() }
    }

    @Test fun differentShuffleHistoriesCannotCollapseToTheSameCheckpoint() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<TideApp>()).build()
        try {
            player.setMediaItems(rows.take(4).map { api.media(it,DIRECT_QUALITY) },1,12345)
            player.useMode(QueueMode.RANDOM)
            fun order(vararg indices: Int) = player.setShuffleOrder(
                androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(indices,17L))
            order(0,1,3,2)
            val before = player.resumeWindow()!!
            assertEquals(3,player.nextMediaItemIndex)
            order(2,1,0,3)
            assertEquals(0,player.nextMediaItemIndex)
            assertNotEquals(before,player.resumeWindow())
            assertFalse(player.playWhenReady)
        } finally { player.release() }
    }

    @Test fun encryptedShuffleRestoresDuplicatePositionsAndOnlyStartsOnRequest() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("shuffle-restart").toFile()
        val cache = LibraryCache(dir) { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 9 },"AES") }
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val provider = localSource(app)
        val owner = provider.account.keyId
        val original = ExoPlayer.Builder(app).build()
        val restored = ExoPlayer.Builder(app).build()
        try {
            for (size in listOf(32,601)) {
                val cursor = size / 2
                val songs = rows.take(size).toMutableList()
                songs[cursor] = songs[cursor-1]
                val order = (size-1 downTo 0).toList()
                original.setMediaItems(songs.map { provider.media(it,0) },cursor,12345L)
                original.useMode(QueueMode.RANDOM)
                original.setShuffleOrder(androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(order.toIntArray(),17L))
                val window = original.resumeWindow()!!
                val preview = if (size <= 50) window else {
                    assertTrue(cache.archiveQueue(owner,original.currentTimeline,"large",true))
                    window.copy(queueStamp = "large",queueCursor = cursor)
                }
                cache.write(owner,resumeQuery,preview)
                assertNull(cache.restoreQueue("another-user"))
                val saved = checkNotNull(cache.restoreQueue(owner))
                assertEquals(order,saved.shuffleOrder)
                assertEquals(cursor,saved.cursor)
                assertFalse(restored.playWhenReady)
                assertTrue(restored.startQueue(provider,saved.items,saved.cursor,AUTO_QUALITY,
                    QueueMode.valueOf(saved.mode),saved.positionMs,restoredOrder = saved.shuffleOrder))
                assertEquals(order,restored.currentTimeline.shuffleSequence())
                assertEquals(cursor,restored.currentMediaItemIndex)
                assertEquals(cursor-1,restored.nextMediaItemIndex)
                assertEquals(12345L,restored.currentPosition)
                restored.pause()
                restored.clearMediaItems()
            }
            assertNull(listOf(0,0).validatedOrder(2))
            assertNull(listOf(0,2).validatedOrder(2))
            assertNull(emptyList<Int>().validatedOrder(2))
        } finally { original.release(); restored.release(); dir.deleteRecursively() }
    }

    @Test fun resumeRebuildsDirectStreamsForTheCurrentAccountWithoutReusingSessionIds() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<TideApp>()).build()
        try {
            val old = api.media(rows[0],DIRECT_QUALITY)
            player.setMediaItem(old)
            val snap = player.resumeWindow()!!
            val refreshed = Emby(api.account.copy(token = "rotated"))
            val rebuilt = refreshed.media(snap.items.single(),DIRECT_QUALITY)
            assertNotEquals(old.mediaMetadata.extras!!.getString("session"),rebuilt.mediaMetadata.extras!!.getString("session"))
            assertEquals("true",rebuilt.localConfiguration!!.uri.getQueryParameter("Static"))
            assertFalse(rebuilt.localConfiguration!!.uri.toString().contains("rotated"))
            assertFalse(player.playWhenReady)
        } finally { player.release() }
    }

    @Test fun countOnlyRestoreValidatesEvenTheLastChunk() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("count-only").toFile()
        val cache = LibraryCache(dir) { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 7 },"AES") }
        try {
            assertNull(cache.readIndexCount("other"))
            assertTrue(cache.writeIndex("test",emptyList()))
            assertEquals(0,cache.readIndexCount("test"))
            assertTrue(cache.writeIndex("test",rows))
            assertEquals(rows.size,cache.readIndexCount("test"))
            val file = dir.walk().single { it.extension == "idx" }
            java.io.RandomAccessFile(file,"rw").use { it.setLength(it.length()-1) }
            assertNull(cache.readIndexCount("test"))
            assertNull(cache.readIndex("test"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun fullEncryptedResumeKeepsAbsoluteCursorAndFallsBackOnMismatchedArchive() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("queue-restart").toFile()
        val cache = LibraryCache(dir) { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 7 },"AES") }
        val cursor = 15_783
        val owner = "test"
        val stamp = java.util.UUID.randomUUID().toString()
        try {
            val preview = ShelfSnapshot(rows.subList(cursor-10,cursor+40),emptyList(),50,cursor = 10,
                positionMs = 18322,mode = QueueMode.RANDOM.name,queueStamp = stamp,queueCursor = cursor)
            assertTrue(cache.writeIndex(resumeOwner(owner),rows,stamp = stamp))
            cache.write(owner,resumeQuery,preview)
            val start = System.nanoTime()
            val short = cache.read(owner,resumeQuery)!!
            println("LIB20K encryptedPreview us=${(System.nanoTime()-start)/1000}")
            assertEquals(rows[cursor],short.items[short.cursor])
            val full = checkNotNull(cache.restoreQueue(owner))
            println("LIB20K encryptedRestorePlusPreview us=${(System.nanoTime()-start)/1000}")
            assertEquals(rows,full.items)
            assertEquals(cursor,full.cursor)
            assertEquals(18322,full.positionMs)
            assertEquals(QueueMode.RANDOM.name,full.mode)
            assertNull(cache.restoreQueue("other"))
            cache.write(owner,resumeQuery,preview.copy(queueStamp = "stale"))
            assertEquals(50,cache.restoreQueue(owner)!!.items.size)
            cache.discard(owner)
            assertNull(cache.readIndex(resumeOwner(owner)))
        } finally { dir.deleteRecursively() }
    }

    @Test fun measureLargeLibrary() {
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        val startHeap = used()
        val peak = AtomicLong(startHeap)
        val stop = AtomicBoolean(false)
        val sampler = kotlin.concurrent.thread(isDaemon = true) {
            while (!stop.get()) {
                peak.updateAndGet { maxOf(it,used()) }
                Thread.sleep(5)
            }
        }
        fun <T> timed(name: String, run: () -> T): T {
            val start = System.nanoTime()
            return run().also { println("LIB20K $name us=${(System.nanoTime()-start)/1000}") }
        }
        try {
            val first = timed("preview") { rows.take(50) }
            assertEquals(50,first.size)
            val sorted = timed("alphabet") { letterIndex(rows,false) }
            assertEquals(20000,sorted.groups.sumOf { it.count })
            val filtered = timed("filter") { rows.filter { it.artist == "艺人 1" } }
            assertTrue(filtered.isNotEmpty())
            val scoped = rows.map(api::scoped)
            val results = timed("search") { searchIndex(scoped,null) }
            assertEquals(20_000,results.first.songs.size)
            val from = 15783
            val range = initialRange(rows.size,from)
            val window = timed("buildWindow") { runBlocking { api.buildPart(rows,range,0) } }
            assertEquals(32,window.size)
            assertEquals(rows[from].id,window[from-range.first].mediaId)
            println("LIB20K beforeTailMiB=${used()/MB}")
            val media = timed("finishQueue") { runBlocking {
                api.buildPart(rows,0 until range.first,0) + window +
                    api.buildPart(rows,range.last+1 until rows.size,0)
            } }
            val timeline = ListTimeline(media)
            val decoded = timed("firstScreenOfTimeline") {
                QueueRows(timeline).also { list -> repeat(20) { list[from+it] } }
            }
            assertEquals(rows[from].id,decoded[from].id)
            assertEquals(20_000,decoded.size)
            val order = timed("permutation") { randomOrder(rows.size,from,kotlin.random.Random(19)) }
            assertEquals(from,order.first())
            assertEquals(rows.size,order.toSet().size)
            val random = timed("shuffle") { rows.shuffled(kotlin.random.Random(19)) }
            assertEquals(20000,random.toSet().size)
            assertEquals(rows.map { it.id }.toSet(),random.map { it.id }.toSet())
        } finally {
            stop.set(true)
            sampler.join()
            println("LIB20K sampledPeakMiB=${peak.get()/MB} deltaMiB=${(peak.get()-startHeap)/MB}")
        }
    }
}
