@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.ComponentName
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class PlaybackAction(val id: String) {
    PLAY("play"), PAUSE("pause"), NEXT("next"), PREVIOUS("previous"), FAVORITES("favorites"),
    SHUFFLE("shuffle"), LOOP("loop"), ORDER("order");

    companion object {
        fun from(id: String?) = entries.firstOrNull { it.id == id }
    }
}

internal val resumeQuery = Query(Kind.HISTORY,"desktop-resume-v1")
private val orderQuery = Query(Kind.HISTORY,"desktop-shuffle-v1")
internal fun resumeOwner(owner: String) = "queue-v2|$owner"

// Called on IO once per archive, not on every periodic position save.
internal suspend fun LibraryCache.archiveQueue(owner: String, timeline: androidx.media3.common.Timeline,
                                               stamp: String, shuffled: Boolean): Boolean {
    if (!writeIndex(resumeOwner(owner),QueueRows(timeline,cache = false),stamp = stamp)) return false
    if (shuffled) write(owner,orderQuery,ShelfSnapshot(emptyList(),emptyList(),timeline.windowCount,
        queueStamp = stamp,shuffleOrder = timeline.shuffleSequence()))
    return true
}

internal suspend fun LibraryCache.restoreQueue(owner: String): ShelfSnapshot? {
    val preview = read(owner,resumeQuery) ?: return null
    if (preview.queueStamp.isEmpty()) return preview
    val rows = readIndex(resumeOwner(owner),preview.queueStamp) ?: return preview
    if (rows.getOrNull(preview.queueCursor)?.id != preview.items.getOrNull(preview.cursor)?.id) return preview
    val order = if (preview.mode == QueueMode.RANDOM.name)
        read(owner,orderQuery)?.takeIf { it.queueStamp == preview.queueStamp }?.shuffleOrder else null
    return preview.copy(items = rows,total = rows.size,cursor = preview.queueCursor,shuffleOrder = order.orEmpty())
}

internal val Player.wantsPlayback get() =
    playWhenReady && playbackState != Player.STATE_ENDED && playerError == null

// Keep a bounded fallback alongside the full archive. Rebuild streams with the active
// account, current credentials and quality, never replay a saved playback URL.
internal fun Player.resumeWindow(): ShelfSnapshot? {
    val current = currentMediaItemIndex
    if (current !in 0 until mediaItemCount) return null
    val first = if (mediaItemCount <= 50) 0 else (current - 10).coerceAtLeast(0)
    val songs = (first until minOf(first + 50,mediaItemCount)).map { getMediaItemAt(it).entry() }
    return ShelfSnapshot(songs,emptyList(),songs.size,cursor = current - first,
        positionMs = if (playbackState == Player.STATE_ENDED) 0 else currentPosition.coerceAtLeast(0),
        mode = QueueMode.current(shuffleModeEnabled,repeatMode).name,
        shuffleOrder = if (shuffleModeEnabled && mediaItemCount <= 50) currentTimeline.shuffleSequence() else emptyList())
}

// Buffering can last until process death on a weak connection. A pause or
// subsequent seek while paused must persist even if READY never arrives.
// Ignore timeline construction so a partial large queue cannot replace its archive.
internal fun Player.shouldCheckpoint(events: Player.Events): Boolean =
    playbackState != Player.STATE_BUFFERING || (!playWhenReady &&
        (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) ||
            events.contains(Player.EVENT_POSITION_DISCONTINUITY) && !events.contains(Player.EVENT_TIMELINE_CHANGED)))

internal fun Player.transport(action: PlaybackAction): Boolean {
    if (currentMediaItem == null) return action == PlaybackAction.PAUSE
    when (action) {
        PlaybackAction.PLAY -> {
            if (playbackState == Player.STATE_ENDED) seekToDefaultPosition(0)
            if (playbackState == Player.STATE_IDLE) prepare()
            play()
        }
        PlaybackAction.PAUSE -> pause()
        PlaybackAction.NEXT -> if (hasNextMediaItem()) seekToNextMediaItem() else return false
        PlaybackAction.PREVIOUS -> if (hasPreviousMediaItem()) seekToPreviousMediaItem() else return false
        PlaybackAction.SHUFFLE -> useMode(QueueMode.RANDOM)
        PlaybackAction.LOOP -> useMode(QueueMode.LOOP)
        PlaybackAction.ORDER -> useMode(QueueMode.ORDER)
        PlaybackAction.FAVORITES -> return false
    }
    return true
}

internal class PlaybackActions(private val app: TideApp) : Player.Listener {
    var player: Player? = null
        private set
    private var pending: Job? = null
    private var lastSave: Job? = null
    private var archive: Deferred<Boolean>? = null
    private var stamp = ""
    private var archivedOwner: String? = null
    private var changedQueue = true

    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) changedQueue = true
    }
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        if (shuffleModeEnabled) changedQueue = true
    }

    var changed: () -> Unit = {}

    fun bind(value: Player?) {
        player?.let { checkpoint(it); it.removeListener(this) }
        player = value
        changedQueue = true
        value?.addListener(this)
        changed()
    }

    fun checkpoint(value: Player) {
        val owner = app.api?.account?.keyId ?: return
        val state = value.resumeWindow() ?: return
        val cursor = value.currentMediaItemIndex
        if (changedQueue || archivedOwner != owner) {
            changedQueue = false
            archivedOwner = owner
            archive?.cancel()
            archive = null
            stamp = ""
            if (value.mediaItemCount > state.items.size) {
                val timeline = value.currentTimeline
                val shuffled = value.shuffleModeEnabled
                val id = java.util.UUID.randomUUID().toString()
                stamp = id
                // Reuse authenticated 300-row chunks. A position update only
                // replaces the small cursor record, never the whole queue.
                archive = app.work.async(Dispatchers.IO) {
                    app.library.archiveQueue(owner,timeline,id,shuffled)
                }
            }
        }
        val pendingArchive = archive
        val id = stamp
        lastSave?.cancel()
        lastSave = app.work.launch {
            val full = pendingArchive?.await() == true
            app.library.write(owner,resumeQuery,if (full) state.copy(queueStamp = id,queueCursor = cursor) else state)
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_REPEAT_MODE_CHANGED,Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,Player.EVENT_PLAYER_ERROR)) {
            changed()
            if (player.shouldCheckpoint(events)) checkpoint(player)
        }
    }

    // UI queue preparation and MediaSession commands share the service's main
    // thread. Only guard work that has not yet installed its first window.
    internal var selectionVersion = 0L
        private set

    internal fun beginSelection(): Long {
        pending?.cancel()
        return ++selectionVersion
    }

    // Session controls (headset, lock screen, noisy output) bypass execute().
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) beginSelection()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        // The service also seeks to the unchanged position after a route retry.
        if (reason == Player.DISCONTINUITY_REASON_SEEK &&
            (oldPosition.mediaItemIndex != newPosition.mediaItemIndex || oldPosition.positionMs != newPosition.positionMs)) {
            beginSelection()
        }
    }

    // One owner on the main thread. A pause must also cancel a pending cold
    // start, even if it is still waiting for a server or a service connection.
    suspend fun execute(action: PlaybackAction): Boolean = withContext(Dispatchers.Main.immediate) {
        beginSelection()
        pending = when (action) {
            PlaybackAction.FAVORITES -> coroutineContext.job
            // A live PLAY can itself seek when restarting an ended queue.
            PlaybackAction.PLAY -> coroutineContext.job.takeIf { player?.currentMediaItem == null }
            else -> null
        }
        try {
            withTimeoutOrNull(7500) { dispatch(action) } ?: false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
        finally { if (pending === coroutineContext.job) pending = null }
    }

    private suspend fun dispatch(action: PlaybackAction): Boolean {
        val live = player
        if (action == PlaybackAction.PAUSE && live == null) return true
        if (action != PlaybackAction.FAVORITES && (action != PlaybackAction.PLAY || live?.currentMediaItem != null))
            return live?.transport(action) == true
        val api = app.api ?: return false
        val oldItem = live?.currentMediaItem
        val snapshot = if (action == PlaybackAction.FAVORITES) {
            val rows = api.load(Query(Kind.FAVORITES),limit = 100).items
            val songs = app.favoriteSync.overlay(api,Kind.FAVORITES,rows).filter { it.type == "Audio" }
            ShelfSnapshot(songs,emptyList(),songs.size,mode = QueueMode.RANDOM.name,
                cursor = songs.indices.randomOrNull() ?: return false)
        } else {
            lastSave?.join()
            app.library.restoreQueue(api.account.keyId) ?: return false
        }
        currentCoroutineContext().ensureActive()
        if (app.api !== api || snapshot.cursor !in snapshot.items.indices) return false
        val quality = app.prefs.getInt("quality",AUTO_QUALITY)
        suspend fun start(p: Player): Boolean {
            if (app.api !== api || player?.currentMediaItem != oldItem) return false
            val mode = QueueMode.entries.firstOrNull { it.name == snapshot.mode } ?: QueueMode.ORDER
            // A routine timeout or pause may stop a cold start, but must not
            // truncate the rest of a queue whose first window is already playing.
            if (snapshot.items.size >= LARGE_QUEUE && p === player) {
                val started = CompletableDeferred<Boolean>()
                val build = app.work.launch {
                    try {
                        p.startQueue(api,snapshot.items,snapshot.cursor,quality,mode,snapshot.positionMs.coerceAtLeast(0),
                            started = { started.complete(true) },restoredOrder = snapshot.shuffleOrder) {
                            app.api === api && player === p && (started.isCompleted || p.currentMediaItem == oldItem)
                        }
                    } finally { started.complete(false) }
                }
                return try { started.await() } finally { if (!started.isCompleted) build.cancel() }
            }
            return p.startQueue(api,snapshot.items,snapshot.cursor,quality,mode,snapshot.positionMs.coerceAtLeast(0),
                restoredOrder = snapshot.shuffleOrder) {
                app.api === api
            }
        }
        player?.let { return start(it) }
        val token = SessionToken(app,ComponentName(app,PlaybackService::class.java))
        val future = MediaController.Builder(app,token).buildAsync()
        try {
            val controller = suspendCancellableCoroutine<MediaController> { c ->
                future.addListener({
                    if (c.isActive) runCatching { future.get() }.fold(c::resume,c::resumeWithException)
                },app.mainExecutor)
            }
            return start(player ?: controller)
        } finally { MediaController.releaseFuture(future) }
    }

}

internal fun TideApp.actionFailed(action: PlaybackAction) {
    val text = when {
        api == null -> "请先在潮音选择音乐来源"
        action == PlaybackAction.FAVORITES -> "暂时无法播放喜欢的歌曲，请检查收藏和连接"
        action == PlaybackAction.PLAY -> "没有可恢复的播放，请先在潮音点一首歌"
        else -> "当前队列无法执行此操作"
    }
    Toast.makeText(this,text,Toast.LENGTH_SHORT).show()
}

// Static Android app shortcuts are also available to compatible routine hosts.
class PlaybackShortcutActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = PlaybackAction.from(intent.action)
        if (action == null || savedInstanceState != null) { finish(); return }
        val app = application as TideApp
        lifecycleScope.launch {
            try { if (!app.controls.execute(action)) app.actionFailed(action) }
            finally { finish() }
        }
    }
}
