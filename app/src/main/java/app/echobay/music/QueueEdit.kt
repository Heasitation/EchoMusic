package app.echobay.music

import androidx.media3.common.MediaItem
import androidx.media3.common.Player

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

// Called only on revocation, with the active entry known to be valid. Work
// backwards so indexes stay valid, including duplicate recordings. No playlist
// mutation at all when the removed service was only a member of the browser.
internal fun Player.removeRevokedRows(allowed: Set<String>) {
    var end = mediaItemCount
    for (i in end - 1 downTo 0) {
        if (getMediaItemAt(i).mediaId.substringBefore(':') !in allowed) continue
        if (i + 1 < end) removeMediaItems(i + 1,end)
        end = i
    }
    if (end > 0) removeMediaItems(0,end)
}
