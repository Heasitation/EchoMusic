package app.echobay.music

import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class ProgressPollingTest {
    @Test
    fun pausedProgressWaitsForEventsAndReleasesItsListener() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val main = Shadows.shadowOf(Looper.getMainLooper())
        val actual = ExoPlayer.Builder(app).build()
        var loading = false
        // Deliver only the event under test. ExoPlayer may also report its
        // initial timeline asynchronously after the first main-loop drain.
        val listeners = mutableSetOf<Player.Listener>()
        val player = object : ForwardingPlayer(actual) {
            override fun isLoading() = loading
            override fun addListener(listener: Player.Listener) {
                check(listeners.add(listener))
            }
            override fun removeListener(listener: Player.Listener) {
                check(listeners.remove(listener))
            }
        }
        fun seek(ms: Long) {
            player.seekTo(ms)
            val changes = androidx.media3.common.FlagSet.Builder().add(Player.EVENT_POSITION_DISCONTINUITY).build()
            listeners.single().onEvents(player,Player.Events(changes))
            main.idle()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val positions = mutableListOf<Long>()
        try {
            val song = Entry("7","Track","","",null,180000,false,"FLAC","Audio",1)
            actual.setMediaItem(localSource(app).media(song,0),12000L)
            main.idle()
            scope.launch {
                while (isActive) {
                    positions.add(player.currentPosition)
                    player.awaitProgressUpdate(waiting = false)
                }
            }
            main.idleFor(60,TimeUnit.SECONDS)
            assertEquals(listOf(12000L),positions)
            assertEquals(1,listeners.size)
            seek(42000L)
            assertEquals(42000L,positions.last())
            assertEquals(1,listeners.size)
            // A paused player starting to load must still update its buffer.
            loading = true
            seek(43000L)
            val atSeek = positions.size
            main.idleFor(1050,TimeUnit.MILLISECONDS)
            assertEquals(atSeek + 3,positions.size)
            assertEquals(0,listeners.size)
            loading = false
            main.idleFor(350,TimeUnit.MILLISECONDS)
            assertEquals(1,listeners.size)
            actual.play()
            seek(44000L)
            val atStart = positions.size
            main.idleFor(1050,TimeUnit.MILLISECONDS)
            assertEquals(atStart + 3,positions.size)
            actual.pause()
            main.idleFor(350,TimeUnit.MILLISECONDS)
            assertEquals(1,listeners.size)
            scope.cancel()
            main.idle()
            assertEquals(0,listeners.size)
            val atExit = positions.size
            actual.play()
            main.idleFor(1,TimeUnit.SECONDS)
            assertEquals(atExit,positions.size)
        } finally {
            scope.cancel()
            actual.release()
        }
    }
}
