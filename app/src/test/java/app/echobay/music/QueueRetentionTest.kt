@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueRetentionTest {
    private val api = Emby(Account("https://example.invalid","test","user","test","device"))
    private fun song(i: Int) = Entry("${i/2}","Track ${i/2}","artist","",null,180000,false,"FLAC","Audio",1)

    // A finite pool isolates decoded-row retention from the size of ExoPlayer's playlist.
    private class Windows(val pool: List<MediaItem>,val count: Int) : Timeline() {
        override fun getWindowCount() = count
        override fun getPeriodCount() = count
        override fun getIndexOfPeriod(uid: Any) = uid as Int
        override fun getUidOfPeriod(index: Int): Any = index
        override fun getPeriod(index: Int, period: Period, setIds: Boolean) = period
        override fun getWindow(index: Int, window: Window, projection: Long) =
            window.also { it.mediaItem = pool[index % pool.size] }
    }

    private fun visit(rows: QueueRows) = List(rows.size) { WeakReference(rows[it]) }

    @Test fun visitAndRestoreLargeQueue() = runBlocking {
        val pool = List(256) { api.media(song(it),DIRECT_QUALITY) }
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory()-runtime.freeMemory()
        for (n in listOf(20000,50000)) {
            val timeline = Windows(pool,n)
            val rows = QueueRows(timeline)
            val held = rows[100]
            assertNotSame(held,rows[101])
            assertNotEquals(rows.key(100),rows.key(101))
            val dir = java.nio.file.Files.createTempDirectory("queue-scale").toFile()
            val cache = LibraryCache(dir) { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 3 },"AES") }
            val owner = "fixture"
            val stop = AtomicBoolean()
            System.gc()
            val start = used()
            val peak = AtomicLong(start)
            val sampler = kotlin.concurrent.thread(isDaemon = true) {
                while (!stop.get()) {
                    peak.updateAndGet { maxOf(it,used()) }
                    Thread.sleep(5)
                }
            }
            try {
                val probes = visit(rows)
                System.gc()
                val retained = probes.count { it.get() != null }
                assertSame(held,rows[100])
                val cursor = n-51
                val archive = QueueRows(timeline,cache = false)
                assertTrue(cache.writeIndex(resumeOwner(owner),archive,stamp = "fixture"))
                val preview = List(50) { archive[cursor-10+it] }
                cache.write(owner,resumeQuery,ShelfSnapshot(preview,emptyList(),50,cursor = 10,
                    queueStamp = "fixture",queueCursor = cursor,positionMs = 4321))
                val restored = checkNotNull(cache.restoreQueue(owner))
                assertEquals(cursor,restored.cursor)
                assertEquals(4321L,restored.positionMs)
                assertEquals(n,restored.items.size)
                assertEquals(archive[cursor],restored.items[cursor])
                assertSame(held,rows[100])
                println("QUEUE_SAMPLE $n $retained ${peak.get()-start}")
            } finally {
                stop.set(true)
                sampler.join()
                dir.deleteRecursively()
            }
        }
    }

    @Test fun repeatedPausedCheckpointsOnlyReadTheLocalWindow() {
        val actual = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<TideApp>()).build()
        try {
            val pool = List(256) { api.media(song(it),DIRECT_QUALITY) }
            val timeline = Windows(pool,50000)
            var cursor = 20000
            var reads = 0
            val player = object : ForwardingPlayer(actual) {
                override fun getCurrentTimeline(): Timeline = timeline
                override fun getMediaItemCount() = timeline.windowCount
                override fun getCurrentMediaItemIndex() = cursor
                override fun getMediaItemAt(index: Int): MediaItem {
                    reads++
                    return pool[index % pool.size]
                }
            }
            repeat(100) {
                cursor++
                val preview = checkNotNull(player.resumeWindow())
                assertEquals(50,preview.items.size)
                assertEquals(pool[cursor % pool.size].mediaId,preview.items[preview.cursor].id)
                assertFalse(player.playWhenReady)
            }
            assertEquals(5000,reads)
        } finally { actual.release() }
    }
}
