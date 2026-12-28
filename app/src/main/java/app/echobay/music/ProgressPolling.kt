package app.echobay.music

import androidx.media3.common.Player
import kotlinx.coroutines.*

// A paused player can still load buffer data. Once it stops loading, wait for
// a seek, resume or another Media3 event instead of sampling a fixed position.
internal suspend fun Player.awaitProgressUpdate(waiting: Boolean) {
    if (playWhenReady || isLoading) {
        delay(if (waiting) 150L else 350L)
        return
    }
    val changed = CompletableDeferred<Unit>()
    val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            changed.complete(Unit)
        }
    }
    addListener(listener)
    try { changed.await() } finally { removeListener(listener) }
}
