package app.echobay.music

import kotlinx.coroutines.*

// Owned by the player thread. State changes arrive through Player.Listener
// even when no periodic work is scheduled.
internal class PlaybackPoll(
    private val scope: CoroutineScope,
    private val intervalMs: Long,
    private val tick: () -> Unit
) {
    private var job: Job? = null

    fun update(playing: Boolean) {
        if (!playing) {
            job?.cancel()
            job = null
        } else if (job == null) {
            job = scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    tick()
                }
            }
        }
    }
}
