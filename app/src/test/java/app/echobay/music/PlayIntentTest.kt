@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PlayIntentTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private fun song(id: String) = Entry(id,id,"","",null,180000,false,"FLAC","Audio",1)

    private fun finish(job: Job) {
        val done = CountDownLatch(1)
        job.invokeOnCompletion { done.countDown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done.await(10,TimeUnit.MILLISECONDS)) {
                assertFalse("Queue build failed",job.isCancelled)
                return
            }
        } while (System.nanoTime() < deadline)
        fail("Queue build did not finish")
    }

    @Test fun pauseWhileCopyingLibraryWins() = interrupt(search = false) { it.pause() }
    @Test fun skipWhileResolvingSearchWins() = interrupt(search = true) { it.seekToNextMediaItem() }
    @Test fun returningToSameTrackStillSupersedesOldSelection() = interrupt(search = true) {
        it.seekToNextMediaItem()
        it.seekToPreviousMediaItem()
        it.seekTo(12000L)
    }
    @Test fun explicitPauseWhileAlreadyPausedWinsWithoutPlayerCallback() =
        interrupt(search = false,playing = false) {
            runBlocking { assertTrue(app.controls.execute(PlaybackAction.PAUSE)) }
        }

    @Test fun selectingCurrentSongWhilePausedWinsWithoutSeek() = interrupt(search = false,playing = false) {
        choose(0)
        assertTrue(it.playWhenReady)
    }
    @Test fun retrySeekingToSamePositionDoesNotDiscardUserSelection() =
        interrupt(search = false,retry = true) { it.seekTo(it.currentPosition) }

    private fun interrupt(search: Boolean, playing: Boolean = true, retry: Boolean = false,
                          command: MusicModel.(Player) -> Unit) {
        val api = localSource(app)
        val p = ExoPlayer.Builder(app).setUsePlatformDiagnostics(false).build()
        val model = MusicModel(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rows = object : AbstractList<Entry>() {
            override val size = if (retry) 510 else if (search) 20_000 else 50_000
            override fun get(index: Int): Entry {
                if (index == 1) {
                    entered.countDown()
                    check(release.await(30,TimeUnit.SECONDS))
                }
                val id = (index + 100).toString()
                return song(if (search) "${api.tag}:$id" else id)
            }
        }
        try {
            p.setMediaItems(listOf(api.media(song("1"),0),api.media(song("2"),0)),0,12000)
            p.playWhenReady = playing
            app.controls.bind(p)
            model.player = object : ForwardingPlayer(p) { override fun prepare() {} }
            model.api = api
            if (search) model.playSearch(rows,rows[100],rows[100],false) else model.play(rows,100)
            val job = checkNotNull(if (search) model.searchPlay else model.queueBuild)
            try {
                assertTrue(entered.await(15,TimeUnit.SECONDS))
                model.command(p)
            } finally { release.countDown() }
            // The main looper has not yet delivered the pending queue result.
            val expectedItem = p.currentMediaItem
            val expectedIntent = p.playWhenReady
            val expectedPosition = p.currentPosition
            finish(job)
            if (search) model.queueBuild?.let(::finish)
            assertEquals(expectedIntent,p.playWhenReady)
            if (retry) {
                assertEquals("200",p.currentMediaItem?.mediaId)
                assertEquals(rows.size,p.mediaItemCount)
            } else {
                assertEquals(expectedItem,p.currentMediaItem)
                assertEquals(2,p.mediaItemCount)
                assertEquals(expectedPosition,p.currentPosition)
            }
        } finally {
            release.countDown()
            model.player = null
            app.controls.bind(null)
            p.release()
        }
    }

    @Test fun explicitSelectionWhilePausedCanStartAndPauseAfterHandoffKeepsTheTail() {
        val api = localSource(app)
        val p = ExoPlayer.Builder(app).setUsePlatformDiagnostics(false).build()
        val model = MusicModel(app)
        var starts = 0
        try {
            p.setMediaItem(api.media(song("1"),0))
            app.controls.bind(p)
            model.player = object : ForwardingPlayer(p) {
                override fun prepare() {}
                override fun play() {
                    starts++
                    p.play()
                    p.pause()
                }
            }
            model.api = api
            model.play(List(510) { song(it.toString()) },200)
            finish(checkNotNull(model.queueBuild))
            assertEquals(1,starts)
            assertFalse(p.playWhenReady)
            assertEquals(510,p.mediaItemCount)
            assertEquals("200",p.currentMediaItem?.mediaId)
            assertEquals(200,p.currentMediaItemIndex)
        } finally {
            model.player = null
            app.controls.bind(null)
            p.release()
        }
    }
}
