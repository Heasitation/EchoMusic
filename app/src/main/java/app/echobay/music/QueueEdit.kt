@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder

private val MediaItem.queueSession get() = mediaMetadata.extras?.getString("session")

private fun Player.sessionAt(index: Int) =
    if (index in 0 until mediaItemCount) getMediaItemAt(index).queueSession else null

// Anchor the gap to playback sessions, not song IDs. Two copies of the same
// recording can be in the queue, and another controller can replace the queue.
internal class QueueRemoval(
    val song: Entry,
    private val index: Int,
    private val before: String?,
    private val after: String?,
    private val pinned: String
) {
    fun restore(model: MusicModel): Boolean {
        val player = model.player ?: return false
        val server = model.playbackApi ?: return false
        if (index !in 0..player.mediaItemCount || !player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) ||
            player.sessionAt(index-1) != before || player.sessionAt(index) != after) return false
        if (server.sources.isNotEmpty() && song.id.substringBefore(':') !in server.routes) return false
        player.addMediaItem(index,server.media(song,model.quality,pinned = pinned))
        return true
    }
}

internal fun MusicModel.removeFromQueue(index: Int, expected: Entry): QueueRemoval? {
    val p = player ?: return null
    if (p.mediaItemCount != queue.size || index !in 0 until p.mediaItemCount || index == p.currentMediaItemIndex ||
        !p.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) || queue.getOrNull(index) !== expected) return null
    val item = p.getMediaItemAt(index)
    if (item.mediaId != expected.id) return null
    val left = p.sessionAt(index-1)
    val right = p.sessionAt(index+1)
    if (left == null && right == null) return null
    val undo = QueueRemoval(expected,index,left,right,item.mediaMetadata.extras?.getString("ccPinned").orEmpty())
    p.removeMediaItem(index)
    return undo
}

// Only called on revocation, after checking that the playing row is valid.
// Never replace the active item. Session IDs, not song IDs, distinguish repeats.
internal fun Player.removeRevokedRows(allowed: Set<String>) {
    val old = currentTimeline
    val window = Timeline.Window()
    fun item(i: Int) = old.getWindow(i,window).mediaItem
    var kept = 0
    val newIndex = IntArray(old.windowCount) { i ->
        if (item(i).mediaId.substringBefore(':') in allowed) kept++ else -1
    }
    if (kept == newIndex.size) return

    // Controller items may omit their local configuration. Only the in-process
    // player can reinsert the original items and restore the exact shuffle order.
    if (this !is ExoPlayer) {
        var end = newIndex.size
        for (i in newIndex.indices.reversed()) {
            if (newIndex[i] < 0) continue
            if (i + 1 < end) removeMediaItems(i + 1,end)
            end = i
        }
        if (end > 0) removeMediaItems(0,end)
        return
    }

    // With interleaved providers individual removals rebuild and publish the
    // timeline for every other row. Edit at most one span per side instead.
    var replaced = false
    fun prune(range: IntRange) {
        val start = range.firstOrNull { newIndex[it] < 0 } ?: return
        val end = range.last { newIndex[it] < 0 }
        val survivors = buildList {
            for (i in start..end) if (newIndex[i] >= 0) add(item(i))
        }
        if (survivors.isEmpty()) removeMediaItems(start,end + 1)
        else {
            replaceMediaItems(start,end + 1,survivors)
            replaced = true
        }
    }
    val current = currentMediaItemIndex
    prune(current + 1 until newIndex.size)
    prune(0 until current)
    if (replaced && shuffleModeEnabled) {
        val order = old.shuffleSequence().mapNotNull { newIndex[it].takeIf { index -> index >= 0 } }
        setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.toIntArray(),kotlin.random.Random.nextLong()))
    }
}
