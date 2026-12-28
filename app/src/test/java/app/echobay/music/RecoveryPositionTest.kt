package app.echobay.music

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class RecoveryPositionTest {
    @Test fun retryFollowsSeekButRejectsAnotherOccurrenceOrFailure() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val song = Entry("1","Track","","",null,180000,false,"FLAC","Audio",1)
        val item = localSource(app).media(song,0)
        fun failure() = PlaybackException("output",null,PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        var error = failure()
        val actual = ExoPlayer.Builder(app).build()
        val player = object : ForwardingPlayer(actual) {
            override fun getPlayerError() = error
        }
        // Start inline and resume only after the command, at recoveryPosition's yield.
        fun retry() = async(start = CoroutineStart.UNDISPATCHED) {
            player.recoveryPosition(error,item,0)
        }
        try {
            actual.setMediaItems(listOf(item,item),0,12000L)
            actual.playWhenReady = true
            val pending = retry()
            assertFalse(pending.isCompleted)
            actual.seekTo(42000L)
            actual.pause()
            assertEquals(42000L,pending.await())
            assertFalse(actual.playWhenReady)

            val stale = retry()
            error = failure()
            assertNull(stale.await())
            val duplicate = retry()
            actual.seekToNextMediaItem()
            assertEquals(1,actual.currentMediaItemIndex)
            assertEquals(item,actual.currentMediaItem)
            assertNull(duplicate.await())
            assertFalse(actual.playWhenReady)
        } finally { actual.release() }
    }
}
