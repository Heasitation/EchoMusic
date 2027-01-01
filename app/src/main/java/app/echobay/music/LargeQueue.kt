@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.random.Random

internal const val LARGE_QUEUE = 500

// Snapshot the immutable timeline, never the live Player. Preserve the identity of
// a row across reads, including when the same song occurs at several positions.
internal class QueueRows(private val timeline: Timeline, cache: Boolean = true) : AbstractList<Entry>() {
    override val size = timeline.windowCount
    private val decoded = if (cache) AtomicReferenceArray<Entry>(size) else null
    private fun item(i: Int) = timeline.getWindow(i,Timeline.Window()).mediaItem
    fun key(i: Int) = item(i).mediaMetadata.extras?.getString("session") ?: "position-$i"
    override fun get(index: Int): Entry {
        val decoded = decoded ?: return item(index).entry()
        decoded.get(index)?.let { return it }
        val row = item(index).entry()
        decoded.compareAndSet(index,null,row)
        return decoded.get(index)
    }
}

internal fun initialRange(size: Int, selected: Int): IntRange {
    require(selected in 0 until size)
    if (size < LARGE_QUEUE) return 0 until size
    val start = (selected - 8).coerceIn(0,size - 32)
    return start until start + 32
}

// Use absolute queue indices: two occurrences of one recording are distinct.
internal fun Timeline.shuffleSequence(): List<Int> {
    val result = ArrayList<Int>(windowCount)
    var index = getFirstWindowIndex(true)
    while (index in 0 until windowCount && result.size < windowCount) {
        result.add(index)
        index = getNextWindowIndex(index,Player.REPEAT_MODE_OFF,true)
    }
    return result
}

internal fun List<Int>.validatedOrder(size: Int): IntArray? {
    if (this.size != size) return null
    val seen = BooleanArray(size)
    for (index in this) {
        if (index !in seen.indices || seen[index]) return null
        seen[index] = true
    }
    return toIntArray()
}

internal fun randomOrder(size: Int, first: Int, random: Random = Random.Default): IntArray {
    val order = IntArray(size) { it }
    order.shuffle(random)
    val index = order.indexOf(first)
    order[index] = order[0]
    order[0] = first
    return order
}

internal suspend fun Emby.buildPart(rows: List<Entry>, range: IntRange, quality: Int,
                                    skipRevoked: Boolean = false): List<MediaItem> =
    withContext(Dispatchers.Default) {
        buildList(range.count()) {
            for (i in range) {
                ensureActive()
                val row = rows[i]
                if (skipRevoked && row.id.substringBefore(':') !in routes) continue
                add(media(row,quality))
            }
        }
    }

// Identity, not just service IDs: signing in again must not revive an old build.
internal fun Emby?.continuesQueue(original: Emby): Boolean =
    this === original || (this != null && sources.isNotEmpty() && sources.size < original.sources.size &&
        sources.all { original.routes[it.tag] === it })

// Use the in-process service player for large lists. Its regular MediaSession
// still owns audio focus, notifications and external controls. Do not send
// thousands of signed playback URLs through the controller command channel.
internal suspend fun Player.startQueue(api: Emby, rows: List<Entry>, selected: Int, quality: Int,
                                       mode: QueueMode, position: Long = 0,
                                       started: () -> Unit = {}, restoredOrder: List<Int> = emptyList(),
                                       beforeSet: () -> Unit = {}, boundOwner: () -> Emby? = { api },
                                       valid: () -> Boolean = { true }): Boolean {
    if (selected !in rows.indices) return false
    val range = initialRange(rows.size,selected)
    val first = if (rows.size < 100) range.map { api.media(rows[it],quality) }
        else api.buildPart(rows,range,quality)
    if (!valid()) return false
    useMode(mode)
    // Bind only when replacing the queue. A canceled build must leave the
    // previous owner intact, including during the mode change above.
    beforeSet()
    setMediaItems(first,selected-range.first,position)
    prepare()
    play()
    started()
    if (range.count() < rows.size) {
        val sessions = first.mapTo(hashSetOf()) { it.mediaMetadata.extras?.getString("session") }
        // Only a genuine removal can narrow the owner. Build the rest against
        // that subset so the first 32 songs never become the entire queue.
        // A further removal during IO invalidates both batches together.
        while (true) {
            if (!valid()) return false
            val owner = boundOwner() ?: return false
            if (!owner.continuesQueue(api)) return false
            val after = owner.buildPart(rows,range.last+1 until rows.size,quality,owner !== api)
            val before = owner.buildPart(rows,0 until range.first,quality,owner !== api)
            currentCoroutineContext().ensureActive()
            if (owner !== boundOwner()) continue
            if (!valid() || (0 until mediaItemCount).none {
                    getMediaItemAt(it).mediaMetadata.extras?.getString("session") in sessions
                }) return false
            if (after.isNotEmpty()) addMediaItems(after)
            if (before.isNotEmpty()) addMediaItems(0,before)
            break
        }
    }
    if (this is ExoPlayer && shuffleModeEnabled && mediaItemCount > 1) {
        val index = currentMediaItemIndex
        val size = mediaItemCount
        val item = currentMediaItem
        val order = withContext(Dispatchers.Default) {
            restoredOrder.validatedOrder(size) ?: randomOrder(size,index)
        }
        if (valid() && shuffleModeEnabled && mediaItemCount == size && currentMediaItemIndex == index && currentMediaItem == item)
            setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order,Random.nextLong()))
    }
    return true
}
