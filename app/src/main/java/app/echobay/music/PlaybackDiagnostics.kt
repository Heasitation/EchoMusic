@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.analytics.AnalyticsListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PlaybackSummary(
    val starts: List<Long> = emptyList(), val switches: List<Long> = emptyList(),
    val stalls: Int = 0, val stalledMs: Long = 0, val errors: Int = 0,
    val recovered: Int = 0, val lastCode: Int? = null
) {
    fun latency(label: String, samples: List<Long>): String {
        if (samples.isEmpty()) return "$label　暂无样本"
        val p95 = if (samples.size < 20) "" else " · P95 ${samples.sorted()[(samples.size * 95 - 1) / 100]} ms"
        return "$label　最近 ${samples.last()} ms$p95 · ${samples.size} 次"
    }
}

// Main thread only. The application keeps numeric aggregates, never MediaItems,
// EventTimes, URLs, exceptions, titles, account IDs or playback session IDs.
internal class PlaybackDiagnostics {
    private val mutable = MutableStateFlow(PlaybackSummary())
    val summary = mutable.asStateFlow()
    private var start: Long? = null
    private var stalled: Long? = null
    private var switching = false
    private var played = false
    private var seeking = false
    private var failed = false

    fun detach(now: Long) {
        finishStall(now)
        start = null
        played = false
        seeking = false
        switching = false
        failed = false
    }

    private fun finishStall(now: Long) {
        val since = stalled ?: return
        stalled = null
        val s = mutable.value
        mutable.value = s.copy(stalledMs = s.stalledMs + (now - since).coerceAtLeast(0))
    }

    fun update(now: Long, state: Int, active: Boolean, playing: Boolean,
               changed: Boolean = false, seek: Boolean = false, error: Int? = null,
               sameRecovery: Boolean = false) {
        if (changed && !(failed && sameRecovery)) {
            val wasPlaying = played || switching
            detach(now)
            switching = wasPlaying
        }
        if (seek && !changed) seeking = true
        if (error != null) {
            finishStall(now)
            val s = mutable.value
            mutable.value = s.copy(errors = s.errors + 1,lastCode = error)
            failed = true
            start = null
            return
        }
        if (!active || state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            finishStall(now)
            start = null
            if (state == Player.STATE_ENDED) detach(now)
            return
        }
        if (playing) {
            finishStall(now)
            var s = mutable.value
            if (failed) s = s.copy(recovered = s.recovered + 1)
            else if (!played) {
                val elapsed = (now - (start ?: now)).coerceAtLeast(0)
                s = if (switching) s.copy(switches = (s.switches + elapsed).takeLast(100))
                    else s.copy(starts = (s.starts + elapsed).takeLast(100))
            }
            mutable.value = s
            played = true
            seeking = false
            switching = false
            failed = false
            start = null
        } else if (state == Player.STATE_BUFFERING) {
            if (!played && start == null && !failed) start = now
            if (played && !seeking && !failed && stalled == null) {
                stalled = now
                mutable.value = mutable.value.copy(stalls = mutable.value.stalls + 1)
            }
            if (seeking) finishStall(now)
        }
    }
}

// Read coherent player state once per batch. Ignore loads for future media periods.
internal class PlaybackMonitor(private val stats: PlaybackDiagnostics) : AnalyticsListener {
    private var seek = false
    private var failedItem: String? = null

    override fun onPositionDiscontinuity(eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
            seek = true
    }

    override fun onEvents(player: Player, events: AnalyticsListener.Events) {
        val changed = events.contains(AnalyticsListener.EVENT_MEDIA_ITEM_TRANSITION)
        val item = player.currentMediaItem
        val now = SystemClock.elapsedRealtime()
        val code = if (events.contains(AnalyticsListener.EVENT_PLAYER_ERROR)) player.playerError?.errorCode else null
        if (item == null) stats.detach(now)
        else stats.update(now,player.playbackState,
            player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            player.isPlaying,changed,seek,code,failedItem == item.mediaId)
        if (changed || player.isPlaying || item == null) failedItem = null
        if (code != null) failedItem = item?.mediaId
        seek = false
    }
}
