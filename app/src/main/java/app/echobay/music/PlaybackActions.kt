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
internal val Player.wantsPlayback get() =
    playWhenReady && playbackState != Player.STATE_ENDED && playerError == null

// Only save a bounded window of track metadata. Rebuild streams with the active
// account, current credentials and quality, never replay a saved playback URL.
internal fun Player.resumeWindow(): ShelfSnapshot? {
    val current = currentMediaItemIndex
    if (current !in 0 until mediaItemCount) return null
    val first = (current - 10).coerceAtLeast(0)
    val songs = (first until minOf(first + 50,mediaItemCount)).map { getMediaItemAt(it).entry() }
    return ShelfSnapshot(songs,emptyList(),songs.size,cursor = current - first,
        positionMs = if (playbackState == Player.STATE_ENDED) 0 else currentPosition.coerceAtLeast(0),
        mode = QueueMode.current(shuffleModeEnabled,repeatMode).name)
}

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
    var changed: () -> Unit = {}

    fun bind(value: Player?) {
        player?.let { checkpoint(it); it.removeListener(this) }
        player = value
        value?.addListener(this)
        changed()
    }

    fun checkpoint(value: Player) {
        val owner = app.api?.account?.keyId ?: return
        val state = value.resumeWindow() ?: return
        lastSave?.cancel()
        lastSave = app.work.launch { app.library.write(owner,resumeQuery,state) }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_REPEAT_MODE_CHANGED,Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,Player.EVENT_PLAYER_ERROR)) {
            changed()
            if (player.playbackState != Player.STATE_BUFFERING) checkpoint(player)
        }
    }

    // One owner on the main thread. A pause must also cancel a pending cold
    // start, even if it is still waiting for a server or a service connection.
    suspend fun execute(action: PlaybackAction): Boolean = withContext(Dispatchers.Main.immediate) {
        pending?.cancel()
        pending = coroutineContext.job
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
            app.library.read(api.account.keyId,resumeQuery) ?: return false
        }
        currentCoroutineContext().ensureActive()
        if (app.api !== api || snapshot.cursor !in snapshot.items.indices) return false
        val quality = app.prefs.getInt("quality",AUTO_QUALITY)
        val media = snapshot.items.map { api.media(it,quality) }
        fun start(p: Player): Boolean {
            if (app.api !== api || player?.currentMediaItem != oldItem) return false
            p.useMode(QueueMode.entries.firstOrNull { it.name == snapshot.mode } ?: QueueMode.ORDER)
            p.setMediaItems(media,snapshot.cursor,snapshot.positionMs.coerceAtLeast(0))
            p.prepare()
            p.play()
            return true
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
