package app.echobay.music

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackPollTest {
    @Test fun idlePauseResumeAndReleaseDoNotLeaveTickersRunning() {
        val main = Shadows.shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val counts = IntArray(3)
        val polls = listOf(500L,700L,1000L).mapIndexed { i,interval ->
            PlaybackPoll(scope,interval) { counts[i]++ }
        }
        fun minute(expected: List<Int>) {
            counts.fill(0)
            main.idleFor(60,TimeUnit.SECONDS)
            assertEquals(expected,counts.toList())
        }
        val idle = listOf(0,0,0)
        val playing = listOf(120,85,60)
        try {
            minute(idle)
            repeat(100) { polls.forEach { it.update(true) } }
            minute(playing)
            polls.forEach { it.update(false) }
            minute(idle)
            repeat(100) {
                polls.forEach { it.update(true); it.update(false) }
            }
            polls.forEach { it.update(true) }
            minute(playing)
        } finally {
            scope.cancel()
        }
        minute(idle)
    }
}
