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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.withPermit

class MusicModel(application: Application) : AndroidViewModel(application), Player.Listener {
    private val app = application as TideApp
    var api by mutableStateOf(app.api)
        internal set
    internal val playbackApi get() = app.queueOwner ?: api
    // Highlighting only needs IDs. Avoid parsing artwork or copying a whole
    // entry each time the currently visible service changes.
    internal val scopedCurrentId by derivedStateOf {
        val owner = playbackApi ?: return@derivedStateOf null
        current?.id?.let { if (owner.sources.isEmpty()) "${owner.tag}:$it" else it }
    }
    internal val browsingCurrentId by derivedStateOf {
        val browser = api ?: return@derivedStateOf null
        val id = scopedCurrentId ?: return@derivedStateOf null
        if (browser.provider(id.substringBefore(':')) == null) null
        else if (browser.sources.isEmpty()) id.substringAfter(':') else id
    }

    var profiles by mutableStateOf(app.profiles)
        internal set
    internal val resources = mutableStateMapOf<String, ResourceCounts>()
    internal val countErrors = mutableStateMapOf<String, String>()
    internal val counting = mutableStateMapOf<String, Boolean>()
    private val countedAt = mutableMapOf<String, Long>()
    private val countSlots = kotlinx.coroutines.sync.Semaphore(2)

    var phoneAllowed by mutableStateOf(app.canReadSongs() && app.prefs.getBoolean("phone.enabled",false))
        private set
    val phone by lazy { localSource(app) }
    fun selectMode(mode: SourceMode) {
        if (mode == SourceMode.PHONE && !app.canReadSongs()) {
            toast("F01 · 请在系统设置中允许潮音读取音乐和音频")
            return
        }
        if (updateProfiles(profiles,mode)) phoneAllowed = app.canReadSongs() && app.prefs.getBoolean("phone.enabled",false)
    }
    internal val resourceScans = ResourceScans(this)
    private fun scanKey(account: Account) =
        (if (account.portalMusic) "portal.songs." else "library.songs.") + digest(account.keyId)

    internal fun recordScanCount(account: Account, count: Int) {
        if (account !in profiles.saved) return
        if (count == 0 && api?.leaves?.any { it.account == account && it.hasSearchResults } == true) return
        app.prefs.edit().putInt(scanKey(account),count).apply()
        val key = account.keyId
        val previous = resources[key]
        resources[key] = (previous ?: ResourceCounts(null,null,portal = account.portalMusic)).copy(scannedSongs = count)
        resourceScans.stopped.remove(key)
    }

    internal fun refreshCounts(force: Boolean = false, only: String? = null) {
        val accounts = if (phoneAllowed) profiles.saved + phone.account else profiles.saved
        for (account in accounts) {
            val key = account.keyId
            if (only != null && key != only || counting[key] == true || key in resourceScans.status) continue
            val last = countedAt[key]
            if (!force && last != null && android.os.SystemClock.elapsedRealtime() - last < 300_000) continue
            counting[key] = true
            countErrors.remove(key)
            val saved = app.prefs.getInt(scanKey(account),-1).takeIf { it >= 0 }
            if (saved != null && key !in resources)
                resources[key] = ResourceCounts(null,null,portal = account.portalMusic,scannedSongs = saved)
            val server = api?.leaves?.find { it.account == account } ?: if (account == phone.account) phone else Emby(account)
            if (force) server.local?.invalidate()
            viewModelScope.launch {
                try {
                    val issues = mutableMapOf<Kind,String>()
                    val result = countSlots.withPermit { server.resources { kind,message -> issues[kind] = message } }
                    ensureActive()
                    if (account in profiles.saved || server.local != null) {
                        val scanned = app.prefs.getInt(scanKey(account),-1).takeIf { it >= 0 }
                        val previous = resources[key]
                        resources[key] = result.copy(
                            scannedSongs = scanned,
                            previousSongs = previous?.songs ?: previous?.previousSongs,
                            albums = result.albums ?: previous?.albums)
                        if (issues.isNotEmpty()) countErrors[key] = issues.entries.joinToString(" · ") {
                            (if (it.key == Kind.ALL) "歌曲" else "专辑") + "：" + it.value
                        }
                        if (result.songs == null && Kind.ALL !in issues && server.local == null) {
                            val pending = library.journal(server.libraryCacheKey).pending()
                            if (force || scanned == null || pending) resourceScans.start(server,force)
                        }
                        countedAt[key] = android.os.SystemClock.elapsedRealtime()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (account in profiles.saved || server.local != null) { countErrors[key] = e.userMessage() }
                } finally {
                    counting.remove(key)
                    if (profiles.saved.any { it.keyId == key && it != account }) refreshCounts()
                }
            }
        }
    }

    internal val buffer get() = app.buffer
    var palette by mutableIntStateOf(app.prefs.getInt("colors", 0))
        private set
    fun setColors(index: Int) {
        palette = index
        app.prefs.edit().putInt("colors",index).apply()
        app.widgets.refresh()
    }
    var adding by mutableStateOf(false)
    internal var lyricAlign by mutableIntStateOf(app.prefs.getInt("lyricAlign",0).coerceIn(0,2))
        private set
    internal fun alignLyrics(value: Int) {
        lyricAlign = value.coerceIn(0,2)
        app.prefs.edit().putInt("lyricAlign",lyricAlign).apply()
    }
    internal var showPhoneLibrary by mutableStateOf(false)
    internal fun includePhone() {
        if (!app.canReadSongs()) return
        app.prefs.edit().putBoolean("phone.enabled",true).apply()
        selectMode(SourceMode.ALL)
        showPhoneLibrary = true
    }
    internal val outputs = OutputProfiles(app.prefs)
    internal val outputRoute = app.output.route
    internal var configRevision by mutableIntStateOf(0)
        private set
    internal var engine by mutableStateOf(Engine.read(app.prefs))
        private set
    internal fun selectEngine(next: Engine) = updateOutput(OutputRoute.GENERAL,outputs.read(OutputRoute.GENERAL,next))
    internal fun updateOutput(route: OutputRoute, profile: OutputProfile?) {
        if (profile == null) outputs.reset(route) else outputs.save(route,profile)
        engine = Engine.read(app.prefs)
        configRevision++
    }
    var carLyrics by mutableStateOf(app.prefs.getBoolean(CAR_KEY,false))
        private set
    fun showCarLyrics(allow: Boolean) {
        carLyrics = allow
        app.prefs.edit().putBoolean(CAR_KEY,allow).apply()
    }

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
    private var candidates: DiscoveryPool? = null
    private var lastDay = java.time.LocalDate.MIN
    val library get() = app.library
    internal val downloads = SongDownloads(this)
    internal var userLists = app.userLists
    init { viewModelScope.launch { userLists.load() } }
    private val pages = android.util.LruCache<Query,Collection>(36)
    private var allSongs = Collection(Query(Kind.ALL))
    private var homePage = Collection(Query(Kind.RECENT))
    internal var charts = PublicCharts(folder = java.io.File(app.cacheDir,"charts"))
    internal var boards by mutableStateOf<List<ChartBoard>>(emptyList())
    internal var chartsLoading by mutableStateOf(false)
    internal var matching by mutableStateOf<ChartEntry?>(null)
    internal var missed by mutableStateOf<ChartEntry?>(null)
    internal var matchError by mutableStateOf("")
    private var matchJob: Job? = null
    private var chartJob: Job? = null
    private var chartTime = 0L

    private var pageJob = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val pageScope get() = CoroutineScope(viewModelScope.coroutineContext + pageJob)
    fun page(query: Query): Collection = when (query.kind) {
        Kind.RECENT -> homePage
        Kind.ALL -> allSongs
        else -> pages.get(query) ?: Collection(query).also { pages.put(query,it) }
    }

    internal fun rescanLibrary(restart: Boolean = false) {
        val page = allSongs
        if (!page.busy) pageScope.launch { page.scanAll(this@MusicModel,api ?: return@launch,manual = true,restart = restart) }
    }

    fun ensurePage(page: Collection, indexed: Boolean = false) {
        pageScope.launch {
            if (page.scanning || page.stopped) return@launch
            if (indexed) while (page.busy) delay(50)
            page.load(this@MusicModel,indexed = indexed)
        }
    }

    fun warmPages() {
        refreshCharts()
        ensurePage(page(Query(Kind.RECENT)))
        pageScope.launch {
            delay(420)
            val kinds = listOf(Kind.FAVORITES, Kind.PLAYLISTS, Kind.ALBUMS, Kind.ARTISTS, Kind.ALL, Kind.HISTORY)
            for (pair in kinds.chunked(2)) {
                app.awaitPlaybackHeadroom()
                pair.map { kind -> launch { page(Query(kind)).load(this@MusicModel) } }.joinAll()
            }
            // Prioritize the first visible detail destinations over a whole-library crawl.
            val front = listOf(Kind.ALBUM to homePage.albums.firstOrNull(),
                Kind.ARTIST to page(Query(Kind.ARTISTS)).items.firstOrNull(),
                Kind.PLAYLIST to page(Query(Kind.PLAYLISTS)).items.firstOrNull())
            for ((kind, entry) in front) {
                app.awaitPlaybackHeadroom()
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
        val owner = api?.libraryCacheKey ?: return
        val home = page.query.kind == Kind.RECENT
        if (home && !page.canSaveHome) return
        val data = ShelfSnapshot(page.items, page.albums, page.total, if (home) discovery else null, chartTime)
        pageScope.launch { library.write(owner, page.query, data) }
    }

    private fun warmHome() {
        (discovery.daily.take(2) + discovery.picks.take(3) + discovery.history.take(2))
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

    fun refreshCharts(force: Boolean = false) {
        if (chartJob?.isActive == true) return
        chartJob = viewModelScope.launch {
            chartsLoading = true
            try { charts.boards(force) { boards = it } }
            finally { chartsLoading = false }
        }
    }

    fun chooseHit(track: ChartEntry, target: Emby? = null) {
        val previous = api ?: return
        val server = target ?: previous
        matchJob?.cancel()
        missed = null
        matching = track
        matchJob = viewModelScope.launch {
            try {
                val hit = server.findTrack(track)
                ensureActive()
                if (api !== previous) return@launch
                if (hit == null) {
                    matchError = "没有匹配到《${track.title}》的相同艺人版本，请换源重试"
                    missed = track
                } else {
                    if (server !== previous) {
                        if (server.local != null) selectMode(SourceMode.PHONE)
                        else if (server.sources.isNotEmpty()) selectMode(SourceMode.ALL)
                        else select(server.account)
                    }
                    if (api?.account == server.account) play(listOf(hit),0)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (api === previous) {
                    matchError = e.issue(Issue("S03","暂时无法查询此来源，请换源重试")).text
                    missed = track
                }
            } finally { if (isActive) matching = null }
        }
    }

    internal fun revisitHome() {
        val pool = candidates ?: return
        if (pool.owner !== api || pool.routes != pool.owner.routeVersions ||
            homePage.busy || homePage.items.isEmpty() || discoveryJob?.isActive == true) return
        discover(homePage.items,reuse = pool)
    }

    internal fun discover(items: List<Entry>, manual: Boolean = false, reuse: DiscoveryPool? = null) {
        val server = api ?: return
        if (items.isEmpty()) return
        val day = java.time.LocalDate.now()
        val pool = candidates
        if (reuse != null && (reuse !== pool || reuse.owner !== server || reuse.routes != server.routeVersions)) return
        if (reuse == null && !manual && day == lastDay && pool?.owner === server &&
            pool.routes == server.routeVersions && pool.recent == items.take(60) && discovery.daily.isNotEmpty()) return
        discoveryJob?.cancel()
        val routes = server.routeVersions
        val previous = discovery.visibleIds()
        val seed = server.mixSeed(day,previous)
        discoveryJob = viewModelScope.launch {
            if (!manual && reuse == null) app.awaitPlaybackHeadroom()
            if (server !== api || routes != server.routeVersions) return@launch
            val (sample,result) = withContext(Dispatchers.Default) {
                val sample = reuse ?: server.discoveryPool(items.take(60),seed)
                sample to sample.rank(seed,previous)
            }
            if (server !== api || routes != server.routeVersions || homePage.items.isEmpty()) return@launch
            candidates = sample
            discovery = result
            lastDay = day
            publishHome()
        }
    }

    val lyricsCache = app.songLyrics.cache
    private val details = android.util.LruCache<String, SongInfo>(24)
    private var readyKey by mutableStateOf("")
    private var lyric by mutableStateOf<Lyrics?>(null)
    var info by mutableStateOf(SongInfo())
        private set
    var fetchingLyrics by mutableStateOf(false)
        private set
    private var songJob: Job? = null
    private var tags: Embedded? = null


    private fun resetSong() {
        songJob?.cancel()
        readyKey = ""
        tags = null
        lyric = null
        info = SongInfo()
        details.evictAll()
        fetchingLyrics = false
    }

    fun infoFor(song: Entry, server: Emby? = playbackApi): SongInfo {
        val key = "${server?.account?.keyId}|${song.id}"
        return if (readyKey == key) info else details.get(key) ?: SongInfo()
    }

    fun lyricsFor(song: Entry): Lyrics? {
        val key = "${playbackApi?.account?.keyId}|${song.id}"
        return if (readyKey == key) lyric else lyricsCache.get(key)
    }

    fun prepareSong(song: Entry, retry: Boolean = false) {
        app.art.warm(song.artwork)
        val server = playbackApi ?: return
        val key = "${server.account.keyId}|${song.id}"
        val embeddedTag = embedded.value?.takeIf { it.owner == server.account.keyId && it.song == song.id }
        if (!retry && key == readyKey && (tags == embeddedTag || lyric?.timed == true)) return
        songJob?.cancel()
        val online = onlineLyrics
        readyKey = key
        tags = embeddedTag
        if (retry) lyricsCache.remove(key)
        lyric = lyricsCache.get(key)
        info = details.get(key) ?: SongInfo()
        fetchingLyrics = lyric == null
        songJob = viewModelScope.launch {
            val provider = server.origin(song.id)
            val id = server.raw(song.id)
            val metadata = async {
                if (details.get(key) != null || provider.local != null) null else provider.metadata(id)
            }
            launch {
                if (provider.local != null) {
                    if (details.get(key) == null) {
                        val local = provider.local.inspect(id) ?: return@launch
                        ensureActive()
                        info = SongInfo(local = local)
                        details.put(key,info)
                    }
                    return@launch
                }
                val item = metadata.await() ?: return@launch
                info = SongInfo(item)
                val artist = info.artistId?.let { provider.metadata(it) }
                ensureActive()
                info = SongInfo(item, artist)
                details.put(key, info)
                info.photo(provider)?.let { app.art.warm(it.artwork?.let(provider::coverUrl)) }
            }
            val result = withContext(Dispatchers.Default) {
                app.songLyrics.resolve(server,song,embeddedTag,online) {
                    metadata.await() ?: details.get(key)?.item ?: org.json.JSONObject()
                }
            }
            ensureActive()
            lyric = result
            fetchingLyrics = false
        }
    }
    val lastAddress get() = app.prefs.getString("address", "").orEmpty()
    var signingIn by mutableStateOf(false)
    var loginError by mutableStateOf<String?>(null)
    var quality by mutableIntStateOf(app.prefs.getInt("quality", 0).takeIf { it == DIRECT_QUALITY || it in aacRates } ?: AUTO_QUALITY)
        private set
    var revision by mutableIntStateOf(0)
    internal val favorites = app.favoriteSync
    private val uploads = Channel<Unit>(Channel.CONFLATED)
    init {
        viewModelScope.launch {
            var retry = 10_000L
            while (isActive) {
                val saved = profiles.saved.map { Emby(it) }
                if (saved.none { favorites.pending(it) > 0 }) {
                    uploads.receive()
                    retry = 10_000L
                    continue
                }
                delay(650)
                uploads.tryReceive()
                if (favorites.flush(saved) > 0) {
                    revision++
                    retry = 10_000L
                }
                if (saved.any { favorites.pending(it) > 0 }) {
                    val wake = withTimeoutOrNull(retry) { uploads.receive() }
                    retry = if (wake != null) 10_000L else (retry*2).coerceAtMost(300_000L)
                }
            }
        }
    }
    internal fun syncFavorites() { uploads.trySend(Unit) }
    var player by mutableStateOf<Player?>(null)
    private var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    var current by mutableStateOf<Entry?>(null)
    internal var outputSession by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
    var audible by mutableStateOf(false)
        private set
    var swipeTracks by mutableStateOf(app.prefs.getBoolean("playback.swipe",true))
        private set
    fun enableSwipe(enabled: Boolean) {
        swipeTracks = enabled
        app.prefs.edit().putBoolean("playback.swipe",enabled).apply()
    }

    fun skipTrack(forward: Boolean) {
        val p = player ?: return
        if (p.mediaItemCount == 0) return
        when {
            forward && p.hasNextMediaItem() -> p.seekToNextMediaItem()
            forward -> toast("已经是最后一首")
            p.hasPreviousMediaItem() -> p.seekToPreviousMediaItem()
            else -> p.seekTo(0L)
        }
    }

    fun supportsQuality(song: Entry? = current, server: Emby? = playbackApi): Boolean {
        if (server == null) return false
        if (song == null) return (api ?: server).leaves.any { it.local == null && !it.account.portalMusic }
        val source = if (server.sources.isEmpty()) server else server.routes[song.id.substringBefore(':')] ?: return false
        return source.local == null && !source.account.portalMusic
    }

    var shuffled by mutableStateOf(false)
    var repeat by mutableIntStateOf(0)
    var trackIndex by mutableIntStateOf(0)
    var queue by mutableStateOf<List<Entry>>(emptyList(),referentialEqualityPolicy())
    var failure by mutableStateOf<String?>(null)
    var expanded by mutableStateOf(false)
    var sleepUntil by mutableLongStateOf(0)
    private var timer: Job? = null
    private var previousRetry = ""
    private var pendingFailure: Job? = null
    internal var queueBuild: Job? = null
        private set
    private var searchPlay: Job? = null
    internal val libraryChanges = mutableMapOf<String,Int>()
    internal var libraryVersion = 0
        private set

    fun toast(text: String) {
        app.mainExecutor.execute { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
    }

    fun login(address: String, name: String, pass: String, alias: String = "", usePortal: Boolean = false) {
        if (signingIn) return
        signingIn = true
        loginError = null
        viewModelScope.launch {
            try {
                val account = Emby.login(address, name, pass, app.device).copy(usePortal = usePortal)
                val next = profiles.activate(account)
                if (updateProfiles(if (alias.isBlank()) next else next.rename(account,alias))) {
                    adding = false
                    toast("已连接 ${profiles.label(account)}")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { loginError = "A01 · " + e.inputHint("请检查服务地址和端口") }
            catch (e: Exception) { loginError = e.userMessage() }
            finally { signingIn = false }
        }
    }

    fun select(account: Account) {
        if (signingIn || account == api?.account) return
        if (updateProfiles(profiles.activate(account))) toast("已切换到 ${profiles.label(account)}")
    }

    internal val lineTester = LineTester()
    private val testingLines = mutableSetOf<String>()
    internal suspend fun selectLine(account: Account, line: ServerLine): String? {
        if (line !in account.allLines) return "线路已变更，请重新选择"
        val selected = line.url.takeUnless { it == account.base }
        var next = account.lines.copy(automatic = false, selected = selected)
        if (selected != null && selected != account.endpoint) {
            val probe = account.lines.copy(extra = listOf(line),selected = null,automatic = false)
            val report = lineTester.check(account.copy(lines = probe))
            val result = report.results[selected]
            if (result?.valid != true) return result?.error ?: "L04 · 线路未通过核验"
            next = next.copy(serverId = report.serverId)
        }
        return if (saveLines(account,next)) null else "F04 · 线路已变更或无法保存"
    }

    internal fun saveLines(account: Account, lines: ServerLines): Boolean {
        if (account !in profiles.saved) return false
        val next = profiles.replaceLines(account,lines)
        if (next == profiles) return true
        val server = api
        val owner = playbackApi
        val provider = server?.leaves?.firstOrNull { it.account == account }
        val playingProvider = owner?.leaves?.firstOrNull { it.account == account }
        val changed = account.endpoint != (lines.selected ?: account.base)
        try {
            app.store(next,server)
        } catch (_: Exception) {
            toast("F04 · 线路保存失败，请解锁后重试")
            return false
        }
        provider?.applyLines(lines)
        if (playingProvider !== provider) playingProvider?.applyLines(lines)
        profiles = next
        if (changed) {
            resourceScans.forget(account.keyId)
            countedAt.remove(account.keyId)
            countErrors.remove(account.keyId)
            refreshCounts()
            if (provider != null) revision++
            if (playingProvider != null) {
                app.buffer.clear(null)
                val p = player
                val song = current
                if (p != null && song != null && owner.origin(song.id) === playingProvider &&
                    p.playbackState != Player.STATE_ENDED) {
                    // Keep the same queue, position, shuffle order and playWhenReady.
                    p.stop()
                    p.prepare()
                }
            }
        }
        return true
    }

    private suspend fun chooseAutomaticLine(provider: Emby, failedSession: String? = null): Boolean {
        val account = provider.account
        if (!account.lines.automatic || account.lines.extra.isEmpty() || !testingLines.add(account.keyId)) return false
        try {
            val result = lineTester.check(account)
            // A healthy information endpoint does not guarantee that the audio stream works.
            if (failedSession != null) {
                val p = player ?: return false
                if (p.playerError == null || p.currentMediaItem?.mediaMetadata?.extras?.getString("session") != failedSession)
                    return false
            } else if (player?.isPlaying == true) return false
            val best = result.best(account.endpoint, excludeCurrent = failedSession != null) ?: return false
            val owner = if (failedSession == null) api else playbackApi
            if (best == account.endpoint || account !in profiles.saved || owner?.leaves?.contains(provider) != true) return false
            val next = account.lines.copy(serverId = result.serverId,selected = best.takeUnless { it == account.base })
            return saveLines(account, next)
        } finally { testingLines.remove(account.keyId) }
    }

    fun renameService(account: Account, alias: String): Boolean {
        val next = profiles.rename(account, alias)
        if (next == profiles) return true
        try {
            // Keep the active controller, queue and any aggregate routes intact.
            app.store(next, api)
        } catch (_: Exception) {
            toast("F05 · 保存备注失败，请解锁手机后重试")
            return false
        }
        profiles = next
        return true
    }

    internal fun saveAggregate(selected: Set<String>): Boolean {
        val next = profiles.withAggregate(selected)
        if (next == profiles) return true
        if (api?.account?.mode == SourceMode.ALL) return updateProfiles(next,SourceMode.ALL)
        try {
            app.store(next,api)
        } catch (_: Exception) {
            toast("F06 · 保存聚合服务失败，请解锁手机后重试")
            return false
        }
        profiles = next
        return true
    }

    fun remove(account: Account, expired: Boolean = false) {
        if (signingIn || !profiles.saved.contains(account)) return
        val oldLabel = profiles.label(account)
        val old = if (account == api?.account) api else Emby(account)
        val next = profiles.without(account)
        val mode = api?.account?.mode ?: SourceMode.SERVER
        // Removing the last included service must not re-enable hidden ones in the mix.
        if (!updateProfiles(next,if (mode == SourceMode.ALL && next.aggregate.isEmpty()) SourceMode.SERVER else mode)) return
        old?.let { downloads.removeSource(it.tag) }
        if (!expired && old != null) favorites.drop(old)
        resourceScans.forget(account.keyId)
        resources.remove(account.keyId)
        app.prefs.edit().remove(scanKey(account)).apply()
        countErrors.remove(account.keyId)
        countedAt.remove(account.keyId)
        app.work.launch {
            library.discard(account.keyId)
            library.discard(account.keyId + PORTAL_CACHE_SUFFIX)
        }
        if (!expired && old != null) app.submit { old.logout() }
        if (expired) {
            val selected = api?.account
            if (selected == null) loginError = "HTTP 401 · $oldLabel 会话已过期，请重新登录"
            else toast("HTTP 401 · $oldLabel 登录已过期，已切换到 ${profiles.label(selected)}")
        }
    }

    private fun Emby.authorized(next: Profiles) = leaves.all {
        if (it.local == null) it.account in next.saved else app.canReadSongs()
    }

    // Browsing filters never enter this path. Only revoke actual credentials
    // (including a replaced login) or phone access, never a hidden membership.
    private fun retainPlayback(next: Profiles): Boolean {
        val owner = app.queueOwner ?: return true
        if (owner.authorized(next)) return true
        val live = app.controls.player ?: player ?: return false
        val active = live.currentMediaItem ?: return false
        val remaining = owner.sources.filter { it.authorized(next) }
        if (remaining.none { it.tag == active.mediaId.substringBefore(':') }) return false

        // Keep namespaced IDs even for a single remaining service. Reuse its
        // existing connection and active HLS sessions, never the removed login.
        val retained = combine(remaining).apply { applyLabels(next) }
        synchronized(owner.hlsOwners) {
            owner.hlsOwners.forEach { (session, account) ->
                if (remaining.any { it.account.keyId == account.keyId }) retained.hlsOwners[session] = account
            }
        }
        val previousSize = live.mediaItemCount
        live.removeRevokedRows(retained.routes.keys)
        if (previousSize != live.mediaItemCount) {
            queue = QueueRows(live.currentTimeline)
            trackIndex = live.currentMediaItemIndex
        }
        app.embedded.value = app.embedded.value?.takeIf { it.song == active.mediaId }
            ?.copy(owner = retained.account.keyId)
        app.bindQueue(retained)
        app.controls.onRoutesPruned?.invoke(retained)
        app.controls.checkpoint(live)
        app.widgets.refresh()
        return true
    }

    private fun updateProfiles(next: Profiles, mode: SourceMode = SourceMode.SERVER): Boolean {
        val selected = app.source(next,mode)
        val switch = api?.account != selected?.account || api?.leaves?.map { it.account } != selected?.leaves?.map { it.account }
        try { app.store(next, if (switch) selected else api) }
        catch (e: Exception) {
            loginError = "F06 · 保存服务失败，请解锁手机后重试"
            toast(loginError!!)
            return false
        }
        // Aggregate visibility is a browse filter, not authorization. A hidden
        // owner may later be revoked without the visible sources changing.
        if (!retainPlayback(next)) {
            queueBuild?.cancel()
            (app.controls.player ?: player)?.run { stop(); clearMediaItems() }
            app.bindQueue(null)
            app.widgets.refresh()
            sleep(0)
            expanded = false
            current = null
            outputSession = null
            audible = false
            playing = false
            queue = emptyList()
            previousRetry = ""
            failure = null
            app.embedded.value = null
            app.buffer.clear(null)
            resetSong()
            toast("播放来源已失效，已停止播放")
        }
        if (profiles.saved.any { it !in next.saved }) {
            lyricsCache.evictAll()
            details.evictAll()
            app.art.clear()
            app.imageLoader.memoryCache?.clear()
        }
        if (switch) {
            pageJob.cancel()
            pageJob = SupervisorJob(viewModelScope.coroutineContext[Job])
            pages.evictAll()
            homePage = Collection(Query(Kind.RECENT))
            allSongs = Collection(Query(Kind.ALL))
            chartTime = 0L
            matching = null
            missed = null
            discoveryJob?.cancel()
            candidates = null
            discovery = Discovery()
            lastDay = java.time.LocalDate.MIN
        }
        profiles.saved.filter { it !in next.saved }.forEach {
            resourceScans.forget(it.keyId)
            countedAt.remove(it.keyId)
        }
        profiles = next
        api = app.api
        syncFavorites()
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
                }.onFailure { connection = null; toast("P01 · 播放器初始化失败，请重试") }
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
        syncFavorites()
        val enabled = app.canReadSongs() && app.prefs.getBoolean("phone.enabled",false)
        if (enabled != phoneAllowed) {
            phoneAllowed = enabled
            selectMode(if (!enabled && server.local != null) SourceMode.SERVER else server.account.mode)
            if (server !== api) return@coroutineScope
        }
        val changes = Channel<String>(Channel.UNLIMITED)
        launch {
            while (isActive) {
                withTimeoutOrNull(60_000) { changes.receive() }?.let { first ->
                    delay(750)
                    libraryVersion++
                    libraryChanges[first] = libraryVersion
                    while (true) {
                        val tag = changes.tryReceive().getOrNull() ?: break
                        libraryChanges[tag] = libraryVersion
                    }
                }
                revision++
            }
        }
        for (provider in server.leaves) launch {
            val local = provider.local
            if (local != null) {
                local.invalidate()
                val observer = object : android.database.ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        local.invalidate()
                        changes.trySend(provider.tag)
                    }
                }
                try {
                    app.contentResolver.registerContentObserver(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,true,observer)
                    awaitCancellation()
                } catch (_: SecurityException) { changes.trySend(provider.tag) }
                finally { app.contentResolver.unregisterContentObserver(observer) }
            } else {
                if (player?.isPlaying != true) chooseAutomaticLine(provider)
                snapshotFlow { profiles.saved.firstOrNull { it.keyId == provider.account.keyId }?.endpoint }
                    .collectLatest { watch(provider, changes) }
            }
        }
    }

    private suspend fun watch(server: Emby, changes: Channel<String>) = coroutineScope {
        var backoff = 2000L
        while (isActive) {
            val done = CompletableDeferred<Unit>()
            val socket = server.watch({ changes.trySend(server.tag) }, { done.complete(Unit) })
            try { done.await() } finally { socket.cancel() }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }

    fun favorite(song: Entry, server: Emby? = api): Boolean {
        if (server == null) return song.favorite
        val key = if (song.type == "Playlist") Kind.SAVED_PLAYLISTS else Kind.FAVORITES
        val id = if (server === api) song.id else api?.forPlayback(server.forList(song))?.id
        return favorites.value(server,song) ?: id?.let { pages.get(Query(key))?.knownFavorite(it) } ?: song.favorite
    }

    fun toggleFavorite(song: Entry, server: Emby? = api) {
        if (server == null) return
        favorites.put(server,song,!favorite(song,server))
        val kind = if (song.type == "Playlist") Kind.SAVED_PLAYLISTS else Kind.FAVORITES
        api?.let { browser ->
            val list = page(Query(kind))
            list.updateFavorites(this,browser)
            if (list.hydrated) save(list)
        }
        syncFavorites()
        if (server.origin(song.id).local != null) revision++
    }

    internal fun playSearch(songs: List<Entry>, row: Entry, choice: Entry, shuffle: Boolean) {
        val active = api ?: return
        searchPlay?.cancel()
        searchPlay = viewModelScope.launch {
            val (index,mixed) = withContext(Dispatchers.Default) {
                val i = songs.indexOfFirst { it.id == row.id }
                i to songs.indices.any { n ->
                    val tag = (if (i == n) choice else songs[n]).id.substringBefore(':')
                    if (active.sources.isEmpty()) tag != active.tag else tag !in active.routes
                }
            }
            if (index < 0 || active !== api) return@launch
            if (mixed) {
                selectMode(SourceMode.ALL)
                if (api?.sources.isNullOrEmpty()) return@launch
                toast("已切换到聚合播放")
            }
            val server = api ?: return@launch
            val resolved = withContext(Dispatchers.Default) {
                songs.mapIndexed { n, entry ->
                    ensureActive()
                    server.forPlayback(if (n == index) choice else entry) ?: return@withContext null
                }
            } ?: return@launch
            if (server !== api) return@launch
            searchPlay = null
            play(resolved,index,shuffle)
            expanded = true
        }
    }

    fun play(items: List<Entry>, index: Int, shuffle: Boolean = false) {
        searchPlay?.cancel()
        val server = api ?: return
        val p = player ?: run { attach(); toast("正在连接播放器，请稍后点播"); return }
        if (index !in items.indices || items[index].type != "Audio") return
        previousRetry = ""
        failure = null
        queueBuild?.cancel()
        val bitrate = quality
        val target = if (p is MediaController) app.controls.player ?: p else p
        val mode = when {
            shuffle -> QueueMode.RANDOM
            p.shuffleModeEnabled -> QueueMode.ORDER
            else -> QueueMode.current(false,p.repeatMode)
        }
        // Once the service has started playing, closing the activity must not
        // cancel the remaining rows. Browsing a different library also leaves
        // this explicit play request intact while the login remains valid.
        val serviceBuild = items.size >= LARGE_QUEUE && target !== p
        val original = target.currentMediaItem
        val intention = target.playWhenReady
        val scope = if (serviceBuild) app.work else viewModelScope
        queueBuild = scope.launch {
            val rows = if (items.size < 100) items.takeIf { list -> list.all { it.type == "Audio" } }
                else withContext(Dispatchers.Default) {
                    items.toList().takeIf { list -> list.all { it.type == "Audio" } }
                }
            if (rows == null) return@launch
            var handedOff = false
            target.startQueue(server,rows,index,bitrate,mode,boundOwner = { app.queueOwner },beforeSet = {
                app.bindQueue(server)
                handedOff = true
            }) {
                // A browse switch alone doesn't supersede a request. A subsequent
                // pause or skip while we built the first window does.
                val validOwner = if (handedOff) app.queueOwner.continuesQueue(server) else
                    (server === api || server.authorized(profiles)) && target.currentMediaItem == original &&
                        target.playWhenReady == intention
                validOwner && (target === p || target === app.controls.player) &&
                    ((serviceBuild && handedOff) || (viewModelScope.isActive && player === p))
            }
        }
    }

    fun playNext(song: Entry) {
        if (song.type != "Audio") return
        val p = player ?: return
        if (current == null) { play(listOf(song), 0); return }
        val owner = playbackApi ?: return
        val browser = api ?: return
        val row = if (owner === browser) song else owner.forPlayback(browser.forList(song))
        if (row == null) {
            toast("这首歌的来源不在当前队列中，请直接点播")
            return
        }
        if (p.shuffleModeEnabled || p.repeatMode == Player.REPEAT_MODE_ONE) p.useMode(QueueMode.ORDER)
        p.addMediaItem(p.currentMediaItemIndex + 1, owner.media(row, quality))
        toast("已设为下一首")
    }

    fun choose(index: Int) {
        val p = player ?: return
        if (index !in 0 until p.mediaItemCount) return
        app.art.warm(queue.getOrNull(index)?.artwork)
        // Selecting the current row resumes at its position, including after a pause.
        if (index != p.currentMediaItemIndex || p.playbackState == Player.STATE_ENDED) {
            p.seekToDefaultPosition(index)
        }
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }

    fun toggle() {
        val p = player ?: return
        if (playing) p.pause() else {
            if (p.playbackState == Player.STATE_ENDED) {
                // Use the same in-process timeline that owns the shuffle order.
                val owner = if (p is MediaController) app.controls.player ?: p else p
                owner.rewindEndedQueue()
            }
            if (p.playbackState == Player.STATE_IDLE) { failure = null; p.prepare() }
            p.play()
        }
    }

    fun canTranscode(): Boolean {
        val source = playbackApi ?: return false
        val song = current ?: return (api ?: source).leaves.any { it.local == null && !it.account.portalMusic && it.account.canTranscodeAudio }
        return supportsQuality(song) && source.origin(song.id).account.canTranscodeAudio
    }

    fun selectPortalRoute(id: String) {
        val p = player ?: return
        val server = playbackApi ?: return
        val song = p.currentMediaItem?.entry() ?: return
        if (song.portalRoutes.isEmpty() || (id.isNotEmpty() && song.portalRoutes.none { it.id == id })) return
        val index = p.currentMediaItemIndex
        val position = p.currentPosition.coerceAtLeast(0L)
        val resume = p.playWhenReady || p.playerError != null
        failure = null
        p.replaceMediaItem(index,server.media(song,quality,pinned = id))
        p.seekTo(index,position)
        p.prepare()
        p.playWhenReady = resume
    }

    fun changeQuality(value: Int) {
        if (!supportsQuality() || (value != AUTO_QUALITY && value != DIRECT_QUALITY &&
                (value !in aacRates || !canTranscode()))) return
        val building = queueBuild
        if (building?.isActive == true) {
            viewModelScope.launch {
                building.join()
                if (queueBuild === building && !building.isCancelled) changeQuality(value)
            }
            return
        }
        if (quality == value && player?.playerError == null) return
        quality = value
        app.prefs.edit().putInt("quality", value).apply()
        val server = playbackApi ?: return
        val p = player ?: return
        if (queue.isEmpty() || server.local != null) return
        val snapshot = queue
        queueBuild?.cancel()
        queueBuild = viewModelScope.launch {
            val media = withContext(Dispatchers.Default) {
                snapshot.map { ensureActive(); server.media(it,value) }
            }
            if (server !== playbackApi || player !== p || snapshot !== queue || !supportsQuality()) return@launch
            val start = p.playWhenReady || p.playerError != null
            failure = null
            p.setMediaItems(media, trackIndex, p.currentPosition)
            p.prepare()
            p.playWhenReady = start
        }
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
        val owner = playbackApi ?: return
        if (rebuild) queue = QueueRows(p.currentTimeline)
        val item = p.currentMediaItem
        val song = item?.entry()
        outputSession = item?.mediaMetadata?.extras?.getString("session")
        if (song?.id != current?.id || (song != null && readyKey != "${owner.account.keyId}|${song.id}")) {
            if (song != null) prepareSong(song) else resetSong()
        }
        current = song
        if (p.isPlaying && !p.isLoading && p.hasNextMediaItem())
            app.art.warm(queue.getOrNull(p.nextMediaItemIndex)?.artwork)
        trackIndex = p.currentMediaItemIndex
        audible = p.isPlaying
        playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playerError == null
        shuffled = p.shuffleModeEnabled
        repeat = p.repeatMode
        if (p.playerError == null && p.playbackState == Player.STATE_READY) failure = null
    }

    override fun onPlayerError(error: PlaybackException) {
        // A retry can fail differently without changing the media session.
        pendingFailure?.cancel()
        val p = player ?: return
        val key = p.currentMediaItem?.mediaMetadata?.extras?.getString("session").orEmpty()
        if (current?.portalRoutes?.isNotEmpty() == true) {
            // The playback service owns route recovery, including background playback.
            val original = app.output.playbackError(key) ?: error
            pendingFailure = viewModelScope.launch {
                delay(500)
                if (p.playerError != null && p.currentMediaItem?.mediaMetadata?.extras?.getString("session") == key) {
                    failure = original.playbackMessage(supportsQuality())
                    expanded = true
                }
            }
            return
        }
        val original = app.output.playbackError(key)?.takeIf { it.errorCode == error.errorCode } ?: error
        if (key != previousRetry && original.connectionFailure() &&
            original.errorCode in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            previousRetry = key
            pendingFailure = viewModelScope.launch {
                delay(2000)
                if (p.playerError != null && p.currentMediaItem?.mediaMetadata?.extras?.getString("session") == key) {
                    val provider = current?.let { playbackApi?.origin(it.id) }
                    if (provider != null && p.playWhenReady && chooseAutomaticLine(provider,key)) return@launch
                    if (p.playerError != null && p.currentMediaItem?.mediaMetadata?.extras?.getString("session") == key) {
                        failure = original.playbackMessage(supportsQuality())
                        expanded = true
                    }
                }
            }
        } else {
            failure = original.playbackMessage(supportsQuality())
            expanded = true
        }
    }
}

@Stable
class Collection(val query: Query) {
    var locateRequest by mutableIntStateOf(0)
    var items by mutableStateOf<List<Entry>>(emptyList(),referentialEqualityPolicy())
    var variants by mutableStateOf<Map<String,List<Entry>>>(emptyMap())
        private set
    var albums by mutableStateOf<List<Entry>>(emptyList())
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var total by mutableIntStateOf(0)
    internal var showingSaved by mutableStateOf(false)
        private set
    internal val canSaveHome get() = !showingSaved && error == null && notice == null && loadedRevision >= 0
    private var homeRoutes: List<Long>? = null
    private var retryAt = 0L
    private var cooldown = 2000L
    private var offset = 0
    private var cursor by mutableStateOf<Map<String,SourceOffset>?>(null)
    internal var letters by mutableStateOf<LetterIndex?>(null)
        private set
    var indexedCount by mutableIntStateOf(0)
        private set
    private var first: Page? = null
    private var version = -1
    val scroll = androidx.compose.foundation.lazy.LazyListState()
    internal var hydrated = false
        private set
    private var loadedRevision = -1
    private var loadedPublication = 0
    internal fun publication(model: MusicModel) = if (query.kind == Kind.LOCAL) model.downloads.publication else 0
    @Volatile private var serial = 0
    val more get() = offset < total
    private var completeFavorites = false
    internal fun knownFavorite(id: String): Boolean? = when {
        items.any { it.id == id } -> true
        completeFavorites -> false
        else -> null
    }
    internal fun updateFavorites(model: MusicModel,api: Emby) {
        val updated = model.favorites.overlay(api,query.kind,items)
        if (updated != items) {
            letters = null
            items = updated
            first = null
            loadedRevision = -1
        }
    }

    internal var scanSources by mutableStateOf<Map<String,ScanSource>>(emptyMap())
        private set
    internal var scannedSongs by mutableIntStateOf(0)
        private set
    internal var scanMessage by mutableStateOf<String?>(null)
        private set
    internal var scanning by mutableStateOf(false)
        private set
    internal var stopped by mutableStateOf(false)
        private set
    private var scanJob: Job? = null
    private var hasFullIndex = false
    internal val resumable get() = scanSources.values.any { it.pending || !it.finished || it.problem != null }
    private var includeViews = false
    internal fun cancelScan() {
        if (scanning) {
            stopped = true
            scanJob?.cancel()
        }
    }

    private suspend fun publishIndex(api: Emby, rows: List<Entry>) {
        val (index, alternatives) = withContext(Dispatchers.Default) {
            val groups = if (api.sources.isNotEmpty()) recordings(rows) else Recordings(rows,emptyMap())
            letterIndex(groups.songs,false) to groups.variants
        }
        letters = index
        variants = alternatives
        items = index.songs
        scannedSongs = rows.size
        offset = items.size
        total = offset
    }

    internal suspend fun scanAll(model: MusicModel, api: Emby, manual: Boolean, restart: Boolean = false): Unit = coroutineScope {
        if (busy || (!manual && version == model.libraryVersion && scanSources.isNotEmpty())) return@coroutineScope
        val generation = model.libraryVersion
        val refresh = api.leaves.filter { source ->
            val prior = scanSources[source.tag]
            when {
                restart || manual && !resumable -> true
                (model.libraryChanges[source.tag] ?: 0) > maxOf(version,0) -> true
                prior == null -> false
                else -> prior.pending || !prior.finished || prior.problem != null
            }
        }.mapTo(hashSetOf()) { it.tag }
        val request = ++serial
        scanJob = coroutineContext[Job]
        busy = true
        stopped = false
        scanning = true
        error = null
        notice = null
        scanMessage = null
        indexedCount = 0
        scanSources = api.leaves.associate { it.tag to ScanSource() }
        val collected = ArrayList<Entry>()
        try {
            model.resourceScans.yieldToLibrary(api.leaves)
            if (items.isEmpty() && !hydrated && !manual) {
                val preview = model.library.read(api.libraryCacheKey,query)
                if (serial != request || api !== model.api) throw CancellationException()
                if (preview != null) {
                    items = preview.items
                    total = preview.total
                }
            }
            includeViews = includeViews || manual
            var published = 0
            api.scanLibrary(includeViews,model.library,refresh,restart,model.getApplication<TideApp>()::awaitPlaybackHeadroom).collect { batch ->
                ensureActive()
                if (serial != request || api !== model.api) throw CancellationException()
                val before = scanSources.getValue(batch.tag)
                scanSources = scanSources + (batch.tag to ScanSource(before.count + batch.rows.size,
                    batch.finished,batch.problem,batch.savedAt,batch.pending))
                if (batch.saveFailed) scanMessage = "部分扫描结果未能保存到设备"
                if (batch.finished && batch.problem == null) {
                    val source = api.leaves.first { it.tag == batch.tag }
                    // An acknowledged event must not trigger another scan on
                    // every switch between the individual and merged views.
                    val changed = model.libraryChanges[batch.tag]
                    if (changed != null && changed <= generation && !batch.saveFailed)
                        model.libraryChanges.remove(batch.tag)
                    model.recordScanCount(source.account,scanSources.getValue(batch.tag).count)
                }
                collected.addAll(batch.rows)
                indexedCount = collected.size
                // Expose useful batches immediately without re-sorting the entire library per request.
                if (!hasFullIndex && collected.size > items.size &&
                    (published == 0 || collected.size - published >= 800)) {
                    val snapshot = withContext(Dispatchers.Default) { collected.toList() }
                    if (serial != request || api !== model.api) throw CancellationException()
                    items = snapshot
                    letters = null
                    variants = emptyMap()
                    published = collected.size
                }
            }
            version = generation
            val failed = scanSources.values.filter { it.problem != null }
            if (failed.isNotEmpty()) {
                error = if (scanSources.size == 1) failed.first().problem else "${failed.size} 个来源扫描未完成"
                scanMessage = if (hasFullIndex) "扫描未完成，保留上次完整曲库" else "扫描未完成，仅显示已读取歌曲"
                if (!hasFullIndex) publishIndex(api,collected)
                return@coroutineScope
            }
            publishIndex(api,collected)
            hasFullIndex = true
            loadedRevision = model.revision
            hydrated = true
            model.save(this@Collection)
            model.warmRows(this@Collection)
        } catch (e: CancellationException) {
            scanMessage = if (hasFullIndex) "已停止，保留完整曲库" else "已停止扫描"
            error = scanMessage
            throw e
        } catch (e: Exception) {
            error = e.userMessage()
            scanMessage = "扫描未完成"
        } finally {
            scanJob = null
            busy = false
            scanning = false
            indexedCount = 0
        }
    }

    internal val hasFailedSources get() = query.kind == Kind.RECENT &&
        cursor?.values?.any { it.error != null } == true

    // Preserve every healthy cursor, including sources with further pages. A
    // failed append resumes at its own offset without replaying earlier tracks.
    internal suspend fun retrySources(model: MusicModel) {
        val server = model.api ?: return
        if (busy || !hasFailedSources) return
        val request = ++serial
        busy = true
        error = null
        try {
            val routes = server.routeVersions
            val result = server.merged(query,0,50,cursor,retryFailed = true)
            if (routes != server.routeVersions) return
            if (serial != request || model.api !== server) return
            cursor = result.cursor
            notice = result.notice
            total = result.total
            offset += result.items.size
            if (result.items.isNotEmpty()) {
                val added = model.favorites.overlay(server,query.kind,result.items)
                items = (items + added).distinctBy { it.id }
                model.save(this)
                model.warmRows(this)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (serial == request && server === model.api) error = e.userMessage()
        } finally {
            if (serial == request) busy = false
        }
    }

    suspend fun load(model: MusicModel, append: Boolean = false, manual: Boolean = false, indexed: Boolean = false) {
        val api = model.api ?: return
        if (query.kind == Kind.ALL) {
            if (indexed || manual) return scanAll(model,api,manual)
            // Background warming may never replace a full or partial scan with 50 rows.
            if (scanSources.isNotEmpty()) return
        }
        val home = query.kind == Kind.RECENT
        val routes = if (home) api.routeVersions else null
        val changed = home && homeRoutes != routes
        if ((!changed && busy && !manual) || (append && !more)) return
        if (changed) {
            homeRoutes = routes
            retryAt = 0L
            cooldown = 2000L
        }
        if (home && !manual && !append && android.os.SystemClock.elapsedRealtime() < retryAt) return
        val published = publication(model)
        val canReuse = !manual && published == loadedPublication
        if (canReuse && !changed && !append && loadedRevision == model.revision && error == null && (!indexed || letters != null)) return
        if (manual) api.leaves.forEach { it.local?.invalidate() }
        val rev = model.revision
        val favPage = query.kind == Kind.FAVORITES || query.kind == Kind.SAVED_PLAYLISTS
        if (manual && favPage) model.syncFavorites()
        val generation = model.libraryVersion
        val request = ++serial
        fun current() = serial == request && api === model.api && (!home || routes == api.routeVersions) &&
            published == publication(model)
        busy = true
        error = null
        try {
            if (!hydrated && !append) {
                val saved = model.library.read(api.libraryCacheKey, query)
                if (!current()) return
                hydrated = true
                if (saved != null) {
                    items = model.favorites.overlay(api,query.kind,saved.items)
                    showingSaved = home && items.isNotEmpty()
                    albums = saved.albums
                    total = saved.total
                    offset = items.size
                    model.restore(saved)
                    model.warmRows(this)
                }
            }
            // Warm the preview from disk only. An indexed open will restore the
            // provider snapshots or continue missing pages, never race a new page 0.
            if (query.kind == Kind.ALL) return
            if (favPage) updateFavorites(model,api)
            coroutineScope {
                val recent = if (!append && query.kind == Kind.RECENT) async {
                    runCatching { api.load(Query(Kind.NEW_ALBUMS), 0, 12) }.getOrNull()
                } else null
                val count = if (append || indexed || letters != null) 50 else maxOf(50, offset)
                val result = if (indexed && canReuse && rev == loadedRevision && first != null) first!!
                    else api.load(query, if (append) offset else 0, count, if (append) cursor else null)
                ensureActive()
                if (!current()) return@coroutineScope
                if (indexed && canReuse && letters != null && generation == version && result == first && notice == null) {
                    loadedRevision = rev
                    return@coroutineScope
                }
                // Retain the complete previous list and rail until a refresh can replace both together.
                val keepIndex = indexed && !append && letters != null
                cursor = result.cursor
                notice = result.notice
                val rows = if (append) items + result.items else result.items
                val unique = if (query.kind == Kind.PLAYLIST) rows else rows.distinctBy { it.id }
                if (!keepIndex) {
                    if (!append) {
                        first = result
                        letters = null
                        variants = emptyMap()
                    }
                    offset = (if (append) offset else 0) + result.items.size
                    total = if (result.items.isEmpty() || (append && unique.size == items.size)) offset else result.total
                    completeFavorites = favPage && !more && result.notice == null
                    items = model.favorites.overlay(api,query.kind,unique,completeFavorites)
                    loadedRevision = rev
                    loadedPublication = published
                }
                if (!append && !keepIndex) {
                    if (home) {
                        showingSaved = false
                        retryAt = 0L
                        cooldown = 2000L
                        // Publish songs before waiting for the independent album shelf.
                        val covers = recent?.await()
                        ensureActive()
                        if (!current()) return@coroutineScope
                        if (covers != null && (covers.notice == null || albums.isEmpty())) albums = covers.items
                        if (unique.isEmpty()) model.discovery = Discovery() else model.discover(unique, manual)
                    }
                    model.save(this@Collection)
                    model.warmRows(this@Collection)
                }
                if (indexed) {
                    indexedCount = unique.size
                    val processed = withContext(Dispatchers.Default) {
                        val rowsById = unique.associateByTo(linkedMapOf()) { it.id }
                        var next = result
                        var start = result.items.size
                        while (next.items.isNotEmpty() && start < next.total) {
                            ensureActive()
                            next = api.load(query, start, 400, next.cursor)
                            if (serial != request) return@withContext null
                            if (next.notice != null) notice = next.notice
                            val before = rowsById.size
                            for (entry in next.items) rowsById[entry.id] = entry
                            if (rowsById.size == before) break
                            start += next.items.size
                            indexedCount = rowsById.size
                        }
                        val rows = rowsById.values.toList()
                        val groups = if (api.sources.isNotEmpty() && query.kind == Kind.SEARCH)
                            recordings(rows) else Recordings(rows,emptyMap())
                        letterIndex(groups.songs,query.kind.grid) to groups.variants
                    }
                    if (processed == null || !current()) return@coroutineScope
                    val (index, versions) = processed
                    version = generation
                    completeFavorites = favPage && notice == null
                    val merged = model.favorites.overlay(api,query.kind,index.songs,completeFavorites)
                    val indexedRows = if (merged === index.songs || merged == index.songs) index
                        else withContext(Dispatchers.Default) { letterIndex(merged,query.kind.grid) }
                    if (!current()) return@coroutineScope
                    val latest = model.favorites.overlay(api,query.kind,indexedRows.songs)
                    first = result
                    loadedRevision = rev
                    loadedPublication = published
                    letters = if (latest == indexedRows.songs) indexedRows else null
                    variants = versions
                    items = latest
                    offset = items.size
                    total = offset
                    if (keepIndex) model.save(this@Collection)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (current()) {
                if (home && !append) {
                    showingSaved = items.isNotEmpty()
                    retryAt = android.os.SystemClock.elapsedRealtime() + cooldown
                    cooldown = (cooldown * 2).coerceAtMost(60_000L)
                }
                if (e is ApiFailure && e.status == 401 && api.sources.isEmpty()) model.logout(true) else error = e.userMessage()
            }
        } finally { if (serial == request) { busy = false; indexedCount = 0 } }
    }
}
