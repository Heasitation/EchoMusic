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
    @Test fun duplicateSelectionSurvivesTraversalButNotPlaylistReplacement() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val model = MusicModel(app)
        val player = ExoPlayer.Builder(app).build()
        try {
            val media = List(600) { api.media(song(it),DIRECT_QUALITY) }
            player.setMediaItems(media,300,3210)
            player.useMode(QueueMode.RANDOM)
            model.api = api
            model.player = player
            val rows = QueueRows(player.currentTimeline)
            model.queue = rows
            val chosen = rows[301]
            assertEquals(rows[300].id,chosen.id)
            assertNotSame(rows[300],chosen)
            rows.forEach { it.title }
            System.gc()
            assertSame(chosen,rows[301])
            assertNull(model.removeFromQueue(301,rows[300]))
            val undo = checkNotNull(model.removeFromQueue(301,chosen))
            assertEquals(599,player.mediaItemCount)
            assertTrue(undo.restore(model))
            model.queue = QueueRows(player.currentTimeline)
            assertNull(model.removeFromQueue(301,chosen))
            assertEquals(media.map { it.mediaId },model.queue.map { it.id })
            assertEquals(300,player.currentMediaItemIndex)
            assertEquals(3210L,player.currentPosition)
            assertTrue(player.shuffleModeEnabled)
            assertFalse(player.playWhenReady)
            player.addMediaItem(0,api.media(song(900),DIRECT_QUALITY))
            assertEquals(301,player.currentMediaItemIndex)
            player.removeMediaItem(0)
            assertEquals(300,player.currentMediaItemIndex)
            assertFalse(player.playWhenReady)
        } finally {
            model.player = null
            player.release()
        }
    }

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

    // Baseline mirrors the original per-position strong cache on the same JVM.
    private class StrongRows(private val timeline: Timeline) : AbstractList<Entry>() {
        override val size = timeline.windowCount
        private val decoded = java.util.concurrent.atomic.AtomicReferenceArray<Entry>(size)
        override fun get(index: Int): Entry {
            decoded.get(index)?.let { return it }
            val row = timeline.getWindow(index,Timeline.Window()).mediaItem.entry()
            decoded.compareAndSet(index,null,row)
            return decoded.get(index)
        }
    }

    private fun visit(rows: List<Entry>) = List(rows.size) { WeakReference(rows[it]) }

    @Test fun visitAndRestoreLargeQueue() = runBlocking {
        val pool = List(256) { api.media(song(it),DIRECT_QUALITY) }
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory()-runtime.freeMemory()
        for (n in listOf(20000,50000)) for (legacy in listOf(true,false,false,true)) {
            val timeline = Windows(pool,n)
            val rows = if (legacy) StrongRows(timeline) else QueueRows(timeline)
            val held = rows[100]
            assertNotSame(held,rows[101])
            if (rows is QueueRows) assertNotEquals(rows.key(100),rows.key(101))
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
                val control = WeakReference(Any())
                System.gc()
                val visitDelta = (used()-start).coerceAtLeast(0)
                val retained = probes.count { it.get() != null }
                // Only assert reclamation when the host actually ran a GC.
                if (legacy) assertEquals(n,retained)
                else if (control.get() == null) assertTrue("retained=$retained",retained < n/10)
                assertSame(held,rows[100])
                val cursor = n-51
                val archive = if (rows is QueueRows) rows.uncached() else QueueRows(timeline,cache = false)
                assertNotSame(held,archive[100])
                assertEquals(held,archive[100])
                assertTrue(cache.writeIndex(resumeOwner(owner),archive,stamp = "fixture"))
                val preview = List(50) { archive[cursor-10+it] }
                cache.write(owner,resumeQuery,ShelfSnapshot(preview,emptyList(),50,cursor = 10,
                    queueStamp = "fixture",queueCursor = cursor,positionMs = 4321))
                val throughWrite = peak.get()-start
                System.gc()
                val beforeRestore = used()
                peak.set(beforeRestore)
                val restored = checkNotNull(cache.restoreQueue(owner))
                val restoreDelta = maxOf(peak.get(),used())-beforeRestore
                assertEquals(cursor,restored.cursor)
                assertEquals(4321L,restored.positionMs)
                assertEquals(n,restored.items.size)
                assertEquals(archive[cursor],restored.items[cursor])
                assertSame(held,rows[100])
                // Size, legacy flag, live rows, post-GC delta, through-write peak, restore peak (bytes).
                println("QUEUE_SAMPLE $n ${if (legacy) 1 else 0} $retained $visitDelta $throughWrite $restoreDelta")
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
