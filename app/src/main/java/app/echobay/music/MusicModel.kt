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
import kotlinx.coroutines.sync.withPermit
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
    internal val resources = mutableStateMapOf<String, ResourceCounts>()
    internal val countErrors = mutableStateMapOf<String, String>()
    internal val counting = mutableStateMapOf<String, Boolean>()
    private val countedAt = mutableMapOf<String, Long>()
    private val countSlots = kotlinx.coroutines.sync.Semaphore(2)

    internal fun refreshCounts(force: Boolean = false) {
        for (account in profiles.saved) {
            val key = account.keyId
            if (counting[key] == true) continue
            val last = countedAt[key]
            if (!force && last != null && android.os.SystemClock.elapsedRealtime() - last < 300_000) continue
            counting[key] = true
            countErrors.remove(key)
            val server = api?.takeIf { it.account == account } ?: Emby(account)
            viewModelScope.launch {
                try {
                    val result = countSlots.withPermit { server.resources() }
                    if (account in profiles.saved) {
                        resources[key] = result
                        countedAt[key] = android.os.SystemClock.elapsedRealtime()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (account in profiles.saved) { resources.remove(key); countErrors[key] = e.userMessage() }
                } finally { counting.remove(key) }
            }
        }
    }

    internal val buffer get() = app.buffer
    var palette by mutableIntStateOf(app.prefs.getInt("colors", 0))
        private set
    fun setColors(index: Int) {
        palette = index
        app.prefs.edit().putInt("colors",index).apply()
    }
    var adding by mutableStateOf(false)
    var onlineLyrics by mutableStateOf(app.prefs.getBoolean("lrclib", false))
        private set
    fun allowOnline(allow: Boolean) {
        onlineLyrics = allow
        app.prefs.edit().putBoolean("lrclib", allow).apply()
        lyricsCache.evictAll()
        readyKey = ""
        current?.let { prepareSong(it, true) }
    }
    val embedded = app.embedded
    var discovery by mutableStateOf(Discovery())
    private var discoveryJob: Job? = null
    private var lastUpdate = 0L
    private var lastDay = java.time.LocalDate.MIN
    val library get() = app.library
    private val pages = android.util.LruCache<Query,Collection>(36)
    private var homePage = Collection(Query(Kind.RECENT))
    private val charts = PublicCharts()
    private var chartJob: Job? = null
    private var chartTime = 0L
    private var retryAfter = 0L
    private var pageJob = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val pageScope get() = CoroutineScope(viewModelScope.coroutineContext + pageJob)
    fun page(query: Query): Collection = if (query.kind == Kind.RECENT) homePage else pages.get(query) ?: Collection(query).also { pages.put(query,it) }

    fun ensurePage(page: Collection) {
        pageScope.launch { page.load(this@MusicModel) }
    }

    fun warmPages() {
        ensurePage(page(Query(Kind.RECENT)))
        pageScope.launch {
            delay(420)
            val kinds = listOf(Kind.FAVORITES, Kind.PLAYLISTS, Kind.ALBUMS, Kind.ARTISTS, Kind.ALL, Kind.HISTORY)
            for (pair in kinds.chunked(2)) {
                pair.map { kind -> launch { page(Query(kind)).load(this@MusicModel) } }.joinAll()
            }
            // Prioritize the first visible detail destinations over a whole-library crawl.
            val front = listOf(Kind.ALBUM to homePage.albums.firstOrNull(),
                Kind.ARTIST to page(Query(Kind.ARTISTS)).items.firstOrNull(),
                Kind.PLAYLIST to page(Query(Kind.PLAYLISTS)).items.firstOrNull())
            for ((kind, entry) in front) {
                if (entry != null) page(Query(kind, entry.id)).load(this@MusicModel)
            }
        }
    }

    fun restore(snapshot: ShelfSnapshot) {
        snapshot.discovery?.let {
            discovery = it
            chartTime = snapshot.chartTime
            warmHome()
        }
    }

    fun save(page: Collection) {
        val account = api?.account ?: return
        val home = page.query.kind == Kind.RECENT
        val data = ShelfSnapshot(page.items, page.albums, page.total, if (home) discovery else null, chartTime)
        pageScope.launch { library.write(account.keyId, page.query, data) }
    }

    private fun warmHome() {
        (discovery.daily.take(2) + discovery.picks.take(3) + discovery.live.take(3) + discovery.history.take(2))
            .forEach { app.art.warm(it.artwork) }
    }

    fun warmRows(page: Collection) {
        (page.items.take(if (page.query.kind == Kind.RECENT) 3 else 2) + page.albums.take(2))
            .forEach { app.art.warm(it.artwork) }
    }

    private fun publishHome() {
        warmHome()
        save(homePage)
    }

    private fun resolveChart(server: Emby, items: List<Entry>, manual: Boolean) {
        val now = System.currentTimeMillis()
        if (chartJob?.isActive == true || (!manual && (now < retryAfter || now - chartTime < 6 * 3600_000L))) return
        chartJob = pageScope.launch {
            val sample = (items + discovery.history + discovery.picks + discovery.daily +
                pages.get(Query(Kind.ALL))?.items.orEmpty()).distinctBy { it.id }
            var matched = false
            charts.resolve(server, sample) { list, label ->
                if (api === server) {
                    matched = true
                    discovery = discovery.copy(live = list, liveLabel = label)
                    warmHome()
                }
            }
            ensureActive()
            if (api !== server) return@launch
            if (matched) chartTime = System.currentTimeMillis()
            else {
                retryAfter = now + 15 * 60_000L
                if (discovery.live.isEmpty()) discovery = discovery.copy(liveLabel = "当前曲库暂无匹配的热歌")
            }
            publishHome()
        }
    }

    fun discover(items: List<Entry>, manual: Boolean = false) {
        val server = api ?: return
        if (items.isEmpty()) return
        val day = java.time.LocalDate.now()
        val time = android.os.SystemClock.elapsedRealtime()
        if (!manual && day == lastDay && (discoveryJob?.isActive == true || time - lastUpdate < 55000)) return
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { server.discover(items.take(60), day) }
            if (server !== api || homePage.items.isEmpty()) return@launch
            val old = discovery
            val fresh = if (lastDay == day && old.daily.isNotEmpty() && !manual) result.copy(daily = old.daily) else result
            if (fresh.live.isNotEmpty()) {
                chartJob?.cancel()
                chartTime = 0
                retryAfter = 0
                discovery = fresh
            } else {
                discovery = if (old.liveLabel.startsWith("Apple Music") || old.liveLabel.startsWith("iTunes"))
                    fresh.copy(live = old.live, liveLabel = old.liveLabel)
                else fresh.copy(liveLabel = if (!manual && System.currentTimeMillis() < retryAfter)
                    "当前曲库暂无匹配的热歌" else "正在匹配热歌榜")
                resolveChart(server, items, manual)
            }
            publishHome()
            lastUpdate = time
            lastDay = day
        }
    }

    val lyricsCache = android.util.LruCache<String, Lyrics>(32)
    private val details = android.util.LruCache<String, SongInfo>(24)
    private var readyKey by mutableStateOf("")
    private var lyric by mutableStateOf<Lyrics?>(null)
    var info by mutableStateOf(SongInfo())
        private set
    var fetchingLyrics by mutableStateOf(false)
        private set
    private var songJob: Job? = null
    private var tags: Embedded? = null
    private val repo = LyricLibrary()

    private fun resetSong() {
        songJob?.cancel()
        readyKey = ""
        tags = null
        lyric = null
        info = SongInfo()
        details.evictAll()
        fetchingLyrics = false
    }

    fun lyricsFor(song: Entry): Lyrics? {
        val key = "${api?.account?.keyId}|${song.id}"
        return if (readyKey == key) lyric else lyricsCache.get(key)
    }

    fun prepareSong(song: Entry, retry: Boolean = false) {
        app.art.warm(song.artwork)
        val server = api ?: return
        val key = "${server.account.keyId}|${song.id}"
        val embeddedTag = embedded.value?.takeIf { it.owner == server.account.keyId && it.song == song.id }
        if (!retry && key == readyKey && (tags == embeddedTag || lyric?.timed == true)) return
        songJob?.cancel()
        val online = onlineLyrics
        readyKey = key
        tags = embeddedTag
        lyric = if (retry) null else lyricsCache.get(key)
        info = details.get(key) ?: SongInfo()
        fetchingLyrics = lyric == null
        songJob = pageScope.launch {
            val cached = lyric
            val metadata = async {
                if (details.get(key) != null) null else server.metadata(song.id)
            }
            launch {
                val item = metadata.await() ?: return@launch
                info = SongInfo(item)
                val artist = info.artistId?.let { server.metadata(it) }
                ensureActive()
                info = SongInfo(item, artist)
                details.put(key, info)
                info.photo(server)?.let { app.art.warm(it.artwork) }
            }
            val result = withContext(Dispatchers.Default) {
                if (cached?.timed == true || (cached != null && embeddedTag == null)) return@withContext cached
                val local = embeddedTag?.let { LyricParser.text(it.raw, "内嵌") }
                if (local?.timed == true) return@withContext local
                val item = metadata.await() ?: details.get(key)?.item ?: org.json.JSONObject()
                val remote = repo.server(server, song.id, item)
                if (remote?.timed == true || remote?.instrumental == true) return@withContext remote
                ensureActive()
                val match = if (online) repo.online(song) else null
                match?.takeIf { it.timed } ?: remote ?: local ?: match
            }
            ensureActive()
            result?.let { lyricsCache.put(key, it) }
            lyric = result
            fetchingLyrics = false
        }
    }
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
        resources.remove(account.keyId)
        countErrors.remove(account.keyId)
        countedAt.remove(account.keyId)
        app.work.launch { library.discard(account.keyId) }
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
            pageJob.cancel()
            pageJob = SupervisorJob(viewModelScope.coroutineContext[Job])
            pages.evictAll()
            homePage = Collection(Query(Kind.RECENT))
            chartTime = 0L
            retryAfter = 0L
            app.art.clear()
            app.buffer.clear(null)
            resetSong()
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
        if (index !in items.indices || items.any { it.type != "Audio" }) return
        previousRetry = ""
        failure = null
        p.shuffleModeEnabled = shuffle
        app.art.warm(items[index].artwork)
        p.setMediaItems(items.map { server.media(it, quality) }, index, 0)
        p.prepare()
        p.play()
    }

    fun playNext(song: Entry) {
        if (song.type != "Audio") return
        val p = player ?: return
        if (current == null) { play(listOf(song), 0); return }
        if (p.shuffleModeEnabled) p.shuffleModeEnabled = false
        p.addMediaItem(p.currentMediaItemIndex + 1, api?.media(song, quality) ?: return)
        toast("已设为下一首")
    }

    fun choose(index: Int) {
        val p = player ?: return
        if (index !in 0 until p.mediaItemCount) return
        app.art.warm(queue.getOrNull(index)?.artwork)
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
        val song = p.currentMediaItem?.entry()
        if (song?.id != current?.id) {
            if (song != null) prepareSong(song) else resetSong()
        }
        current = song
        if (p.hasNextMediaItem()) app.art.warm(queue.getOrNull(p.nextMediaItemIndex)?.artwork)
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
    var notice by mutableStateOf<String?>(null)
    var total by mutableIntStateOf(0)
    private var offset = 0
    val scroll = androidx.compose.foundation.lazy.LazyListState()
    private var hydrated = false
    private var loadedRevision = -1
    private var serial = 0
    val more get() = offset < total

    suspend fun load(model: MusicModel, append: Boolean = false, manual: Boolean = false) {
        val api = model.api ?: return
        if (busy && !manual || append && !more) return
        if (!manual && !append && loadedRevision == model.revision && error == null) return
        val rev = model.revision
        val request = ++serial
        busy = true
        error = null
        try {
            if (!hydrated && !append) {
                val saved = model.library.read(api.account.keyId, query)
                if (serial != request || api !== model.api) return
                hydrated = true
                if (saved != null) {
                    items = saved.items
                    albums = saved.albums
                    total = saved.total
                    offset = items.size
                    model.restore(saved)
                    model.warmRows(this)
                }
            }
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
                if (!append) notice = result.notice
                val rows = if (append) items + result.items else result.items
                val unique = if (query.kind == Kind.PLAYLIST) rows else rows.distinctBy { it.id }
                offset = (if (append) offset else 0) + result.items.size
                total = if (result.items.isEmpty() || (append && unique.size == items.size)) offset else result.total
                items = unique
                loadedRevision = rev
                if (!append) {
                    if (query.kind == Kind.RECENT) {
                        if (unique.isEmpty()) model.discovery = Discovery() else model.discover(unique, manual)
                    }
                    model.save(this@Collection)
                    model.warmRows(this@Collection)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (serial == request && api === model.api) {
                if (e is ApiFailure && e.status == 401) model.logout(true) else error = e.userMessage()
            }
        } finally { if (serial == request) busy = false }
    }
}
