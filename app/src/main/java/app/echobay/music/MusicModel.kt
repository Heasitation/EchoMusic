package app.echobay.music

import android.app.Application
import android.content.ComponentName
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.*
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.imageLoader
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

fun Throwable.userMessage(): String = when (this) {
    is ApiFailure, is IllegalArgumentException -> message ?: "请检查输入"
    is JSONException -> "服务器没有返回标准 Emby 数据，请确认地址"
    is UnknownHostException -> "找不到服务器，请检查域名和网络"
    is SSLException -> "服务器证书验证失败，请核对服务地址"
    else -> "无法连接服务器，请检查网络和端口后重试"
}

class MusicModel(application: Application) : AndroidViewModel(application), Player.Listener {
    private val app = application as TideApp
    var api by mutableStateOf(app.api)
        internal set
    var profiles by mutableStateOf(app.profiles)
        internal set
    var adding by mutableStateOf(false)
    var onlineLyrics by mutableStateOf(app.prefs.getBoolean("lrclib", false))
        private set
    fun allowOnline(allow: Boolean) {
        onlineLyrics = allow
        app.prefs.edit().putBoolean("lrclib", allow).apply()
        lyricsCache.evictAll()
    }
    val embedded = app.embedded
    var discovery by mutableStateOf(Discovery())
    private var discoveryJob: Job? = null
    private var lastUpdate = 0L
    private var lastDay = java.time.LocalDate.MIN
    fun discover(items: List<Entry>, manual: Boolean = false) {
        val server = api ?: return
        if (items.isEmpty()) return
        val day = java.time.LocalDate.now()
        val time = android.os.SystemClock.elapsedRealtime()
        if (!manual && day == lastDay && (discoveryJob?.isActive == true || time - lastUpdate < 55000)) return
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { server.discover(items.take(60), day) }
            if (server !== api) return@launch
            val oldDaily = discovery.daily
            discovery = if (lastDay == day && oldDaily.isNotEmpty() && !manual) result.copy(daily = oldDaily) else result
            lastUpdate = time
            lastDay = day
        }
    }

    val lyricsCache = android.util.LruCache<String, Lyrics>(32)
    val lastAddress get() = app.prefs.getString("address", "").orEmpty()
    var signingIn by mutableStateOf(false)
    var loginError by mutableStateOf<String?>(null)
    var quality by mutableIntStateOf(app.prefs.getInt("quality", 0))
        private set
    var revision by mutableIntStateOf(0)
    val likes = mutableStateMapOf<String, Boolean>()
    private val pending = mutableSetOf<String>()
    var player by mutableStateOf<Player?>(null)
    private var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    var current by mutableStateOf<Entry?>(null)
    var playing by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var shuffled by mutableStateOf(false)
    var repeat by mutableIntStateOf(0)
    var trackIndex by mutableIntStateOf(0)
    var queue by mutableStateOf<List<Entry>>(emptyList())
    var failure by mutableStateOf<String?>(null)
    var expanded by mutableStateOf(false)
    var sleepUntil by mutableLongStateOf(0)
    private var timer: Job? = null
    private var previousRetry = ""

    fun toast(text: String) { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }

    fun login(address: String, name: String, pass: String) {
        if (signingIn) return
        signingIn = true
        loginError = null
        viewModelScope.launch {
            try {
                val account = Emby.login(address, name, pass, app.device)
                if (updateProfiles(profiles.activate(account))) adding = false
            } catch (e: Exception) { loginError = e.userMessage() }
            finally { signingIn = false }
        }
    }

    fun select(account: Account) {
        if (signingIn || account == api?.account) return
        updateProfiles(profiles.activate(account))
    }

    fun remove(account: Account, expired: Boolean = false) {
        if (signingIn || !profiles.saved.contains(account)) return
        val old = if (account == api?.account) api else Emby(account)
        if (!updateProfiles(profiles.without(account))) return
        if (!expired && old != null) app.submit { old.logout() }
        if (expired) {
            if (api == null) loginError = "会话已过期，请重新登录"
            else toast("原服务登录已过期，已切换服务")
        }
    }

    private fun updateProfiles(next: Profiles): Boolean {
        val switch = api?.account != next.current
        if (switch) {
            player?.run { stop(); clearMediaItems() }
            sleep(0)
            expanded = false
            current = null
            queue = emptyList()
            likes.clear()
            pending.clear()
            previousRetry = ""
            failure = null
            lyricsCache.evictAll()
            app.embedded.value = null
            discoveryJob?.cancel()
            discovery = Discovery()
            lastDay = java.time.LocalDate.MIN
            app.imageLoader.memoryCache?.clear()
        }
        try { app.store(next) }
        catch (e: Exception) {
            loginError = "保存服务失败，请解锁手机后重试"
            toast(loginError!!)
            return false
        }
        profiles = next
        api = app.api
        loginError = null
        return true
    }

    fun logout(expired: Boolean = false) {
        api?.let { remove(it.account, expired) }
    }

    fun attach() {
        if (connection != null) return
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        connection = future
        future.addListener({
            if (connection === future) {
                runCatching { future.get() }.onSuccess {
                    player = it
                    it.addListener(this)
                    sync(it, true)
                }.onFailure { connection = null; toast("播放器初始化失败，请重试") }
            }
        }, app.mainExecutor)
    }

    override fun onCleared() {
        player?.removeListener(this)
        connection?.let { MediaController.releaseFuture(it) }
        connection = null
        super.onCleared()
    }

    suspend fun monitor(server: Emby) = coroutineScope {
        val changes = Channel<Unit>(Channel.CONFLATED)
        launch {
            while (isActive) {
                withTimeoutOrNull(60_000) { changes.receive(); delay(750) }
                changes.tryReceive()
                revision++
            }
        }
        var backoff = 2000L
        while (isActive) {
            val done = CompletableDeferred<Unit>()
            val socket = server.watch({ changes.trySend(Unit) }, { done.complete(Unit) })
            try { done.await() } finally { socket.cancel() }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }

    fun favorite(song: Entry) = likes[song.id] ?: song.favorite
    fun toggleFavorite(song: Entry) {
        val server = api ?: return
        if (!pending.add(song.id)) return
        val next = !favorite(song)
        likes[song.id] = next
        viewModelScope.launch {
            try {
                server.favorite(song.id, next)
                if (api === server) revision++
            } catch (e: Exception) {
                if (api === server) {
                    likes[song.id] = !next
                    if (e is ApiFailure && e.status == 401) logout(true) else toast("收藏更新失败")
                }
            } finally { if (api === server) pending.remove(song.id) }
        }
    }

    fun play(items: List<Entry>, index: Int, shuffle: Boolean = false) {
        val server = api ?: return
        val p = player ?: run { attach(); toast("正在连接播放器，请稍后点播"); return }
        if (index !in items.indices) return
        previousRetry = ""
        failure = null
        p.shuffleModeEnabled = shuffle
        p.setMediaItems(items.map { server.media(it, quality) }, index, 0)
        p.prepare()
        p.play()
    }

    fun playNext(song: Entry) {
        val p = player ?: return
        if (current == null) { play(listOf(song), 0); return }
        if (p.shuffleModeEnabled) p.shuffleModeEnabled = false
        p.addMediaItem(p.currentMediaItemIndex + 1, api?.media(song, quality) ?: return)
        toast("已设为下一首")
    }

    fun choose(index: Int) {
        val p = player ?: return
        if (index !in 0 until p.mediaItemCount) return
        p.seekToDefaultPosition(index)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }

    fun toggle() {
        val p = player ?: return
        if (playing) p.pause() else {
            if (p.playbackState == Player.STATE_ENDED) p.seekToDefaultPosition(0)
            if (p.playbackState == Player.STATE_IDLE) { failure = null; p.prepare() }
            p.play()
        }
    }

    fun changeQuality(value: Int) {
        quality = value
        app.prefs.edit().putInt("quality", value).apply()
        val server = api ?: return
        val p = player ?: return
        if (queue.isEmpty()) return
        val position = p.currentPosition
        val start = p.playWhenReady || p.playerError != null
        failure = null
        p.setMediaItems(queue.map { server.media(it, value) }, trackIndex, position)
        p.prepare()
        p.playWhenReady = start
    }

    fun sleep(minutes: Int) {
        timer?.cancel()
        sleepUntil = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000 else 0
        if (minutes > 0) timer = viewModelScope.launch {
            delay(minutes * 60_000L)
            player?.pause()
            sleepUntil = 0
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        sync(player, events.contains(Player.EVENT_TIMELINE_CHANGED))
    }

    private fun sync(p: Player, rebuild: Boolean) {
        if (api == null) return
        if (rebuild) queue = List(p.mediaItemCount) { p.getMediaItemAt(it).entry() }
        current = p.currentMediaItem?.entry()
        trackIndex = p.currentMediaItemIndex
        playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playerError == null
        loading = p.playbackState == Player.STATE_BUFFERING
        shuffled = p.shuffleModeEnabled
        repeat = p.repeatMode
        if (p.playerError == null && p.playbackState == Player.STATE_READY) failure = null
    }

    override fun onPlayerError(error: PlaybackException) {
        val p = player ?: return
        val key = p.currentMediaItem?.mediaMetadata?.extras?.getString("session").orEmpty()
        if (key != previousRetry && error.errorCode in listOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            previousRetry = key
            viewModelScope.launch {
                delay(2000)
                if (p.playerError != null && p.currentMediaItem?.mediaMetadata?.extras?.getString("session") == key)
                    p.prepare()
            }
        } else {
            failure = "播放失败 · 可重试或切换音质"
            expanded = true
        }
    }
}

@Stable
class Collection(val query: Query) {
    var items by mutableStateOf<List<Entry>>(emptyList())
    var albums by mutableStateOf<List<Entry>>(emptyList())
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var total by mutableIntStateOf(0)
    private var offset = 0
    private var serial = 0
    val more get() = offset < total

    suspend fun load(model: MusicModel, append: Boolean = false, manual: Boolean = false) {
        val api = model.api ?: return
        if (append && (busy || !more)) return
        val request = ++serial
        busy = true
        error = null
        try {
            coroutineScope {
                val recent = if (!append && query.kind == Kind.RECENT) async {
                    runCatching { api.load(Query(Kind.NEW_ALBUMS), 0, 12).items }.getOrNull()
                } else null
                val count = if (append) 50 else maxOf(50, offset)
                val result = api.load(query, if (append) offset else 0, count)
                val covers = recent?.await()
                ensureActive()
                if (serial != request || api !== model.api) return@coroutineScope
                if (covers != null) albums = covers
                val rows = if (append) items + result.items else result.items
                val unique = if (query.kind == Kind.PLAYLIST) rows else rows.distinctBy { it.id }
                offset = (if (append) offset else 0) + result.items.size
                total = if (result.items.isEmpty() || (append && unique.size == items.size)) offset else result.total
                items = unique
                if (!append && query.kind == Kind.RECENT) model.discover(unique, manual)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (serial == request && api === model.api) {
                if (e is ApiFailure && e.status == 401) model.logout(true) else error = e.userMessage()
            }
        } finally { if (serial == request) busy = false }
    }
}
