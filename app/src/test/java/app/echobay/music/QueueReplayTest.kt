@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class QueueReplayTest {
    @Test fun replayFromPlayer() = replay(true)
    @Test fun replayFromWidget() = replay(false)

    private fun replay(fromPlayer: Boolean) {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val engine = ExoPlayer.Builder(app).build()
        var state = Player.STATE_ENDED
        val player = object : ForwardingPlayer(engine) {
            override fun getPlaybackState() = state
        }
        val model = MusicModel(app).apply { this.player = player }
        fun resume() {
            player.pause()
            if (fromPlayer) model.toggle() else assertTrue(player.transport(PlaybackAction.PLAY))
            assertTrue(player.playWhenReady)
        }
        try {
            // Physical row zero is last in the saved traversal. Two rows share an ID.
            engine.setMediaItems(listOf("a","b","a").map { MediaItem.fromUri("file:///$it") })
            engine.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(intArrayOf(2,1,0),17L))
            engine.useMode(QueueMode.RANDOM)
            engine.seekTo(0,9000L)
            resume()
            assertEquals(2,engine.currentMediaItemIndex)
            assertEquals(1,engine.nextMediaItemIndex)
            assertEquals(listOf(2,1,0),engine.currentTimeline.shuffleSequence())
            state = Player.STATE_READY
            engine.seekTo(1,4200L)
            resume()
            assertEquals(1,engine.currentMediaItemIndex)
            assertEquals(4200L,engine.currentPosition)
            engine.useMode(QueueMode.ORDER)
            state = Player.STATE_ENDED
            resume()
            assertEquals(0,engine.currentMediaItemIndex)
        } finally {
            engine.release()
        }
    }
}
