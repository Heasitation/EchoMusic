package app.echobay.music

import androidx.media3.common.Player
import org.junit.Assert.*
import org.junit.Test

class PlaybackDiagnosticsTest {
    @Test fun excludesPauseSeekAndInitialJoinAndCountsOnlySameTrackRecovery() {
        val stats = PlaybackDiagnostics()
        fun buffer(t: Long, next: Boolean = false, seek: Boolean = false) =
            stats.update(t,Player.STATE_BUFFERING,true,false,next,seek)
        fun ready(t: Long) = stats.update(t,Player.STATE_READY,true,true)
        buffer(10,true)
        ready(110)
        buffer(150,seek = true)
        buffer(180)
        ready(300)
        buffer(400)
        buffer(410)
        stats.update(460,Player.STATE_BUFFERING,false,false)
        ready(700)
        buffer(800,true)
        buffer(810,true)
        ready(850)
        stats.update(900,Player.STATE_IDLE,true,false,error = 2002)
        buffer(950)
        ready(970)
        stats.update(980,Player.STATE_IDLE,true,false,error = 2004)
        buffer(990,true)
        ready(1000)
        assertEquals(PlaybackSummary(listOf(100L),listOf(40L,10L),1,60,2,1,2004),stats.summary.value)
    }

    @Test fun boundedP95AndNoSyntheticSamplesForAbandonedStarts() {
        val stats = PlaybackDiagnostics()
        for (i in 1..105) {
            stats.update(0,Player.STATE_BUFFERING,true,false,true)
            stats.update(i.toLong(),Player.STATE_READY,true,true)
            stats.detach(i.toLong())
        }
        stats.update(500,Player.STATE_BUFFERING,true,false,true)
        stats.detach(501)
        val summary = stats.summary.value
        assertEquals(100,summary.starts.size)
        assertTrue(summary.latency("起播",summary.starts).contains("P95 100 ms"))
        assertFalse(summary.latency("起播",listOf(1L)).contains("P95"))
    }
}
