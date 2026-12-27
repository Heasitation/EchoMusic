@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.app.AppOpsManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.*
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*
import java.util.UUID

internal val Uri.isNetworkAudio: Boolean get() = scheme == "http" || scheme == "https"

// A MediaController can receive an item without its localConfiguration.
// Carry just the transport flag across the session, never the stream URL.
internal val MediaItem.isNetworkAudio: Boolean get() =
    localConfiguration?.uri?.isNetworkAudio ?: (mediaMetadata.extras?.getBoolean("networkAudio") == true)

fun Emby.media(song: Entry, quality: Int, pinned: String = "", skip: Set<String> = emptySet()): MediaItem {
    val key = UUID.randomUUID().toString().replace("-", "")
    val provider = origin(song.id)
    val id = raw(song.id)
    val requested = if (provider.local != null) AUTO_QUALITY else provider.account.playbackQuality(quality)
    val original = requested == AUTO_QUALITY && provider.local == null && !provider.account.portalMusic &&
        song.preferOriginal()
    val target = if (original) DIRECT_QUALITY else requested
    val uri = if (provider.local != null) audioUri(id) else {
        if (sources.isNotEmpty() && target > 0) hlsOwners[key] = provider.account
        val url = provider.stream(id,key,target).withRoutes(song.portalRoutes,pinned,skip)
        Uri.parse(if (sources.isEmpty()) url.toString() else provider.mark(url))
    }
    val extras = Bundle().apply {
        putString("session", key)
        if (song.portalRoutes.isNotEmpty()) {
            putString("ccRoutes",song.portalRoutes.packRoutes().toString())
            putString("ccPinned",pinned)
            putStringArrayList("ccSkipped",ArrayList(skip))
        }
        putBoolean("networkAudio", uri.isNetworkAudio)
        putLong("duration", song.duration)
        putBoolean("favorite", song.favorite)
        putString("format", song.format)
        if (song.signal != TrackSignal()) putString("signal", song.signal.pack().toString())
        putString("albumId", song.albumId)
        putInt("quality", requested)
        putBoolean("autoOriginal",original)
    }
    val metadata = MediaMetadata.Builder().setTitle(song.title).setArtist(song.artist)
        .setAlbumTitle(song.album).setArtworkUri(song.artwork?.let(Uri::parse))
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).setIsPlayable(true).setExtras(extras).build()
    return MediaItem.Builder().setMediaId(song.id).setMediaMetadata(metadata)
        .setUri(uri).build()
}

fun MediaItem.entry(): Entry = with(mediaMetadata) {
    Entry(mediaId, title?.toString().orEmpty(), artist?.toString().orEmpty(), albumTitle?.toString().orEmpty(),
        artworkUri?.toString(), extras?.getLong("duration") ?: 0, extras?.getBoolean("favorite") == true,
        extras?.getString("format").orEmpty(), "Audio", 0, extras?.getString("albumId").orEmpty(),
        signal = TrackSignal.unpack(extras?.getString("signal")?.let { org.json.JSONArray(it) }),
        portalRoutes = unpackRoutes(extras?.getString("ccRoutes")?.let { org.json.JSONArray(it) }))
}

class PlaybackService : MediaSessionService(), Player.Listener {
    private val network by lazy { PlaybackNetwork(this) }
    private var reconnect: Job? = null
    private var retriedSession: String? = null
    private val monitor by lazy { PlaybackMonitor(app.diagnostics) }
    private lateinit var session: MediaSession
    private lateinit var player: ExoPlayer
    private lateinit var car: CarPlayer
    private val floating by lazy { FloatingLyrics(app) }
    private var lyricJob: Job? = null
    private var followingOverlay = false
    private val overlayAccess = AppOpsManager.OnOpChangedListener { _,_ ->
        scope.launch {
            if (player.isPlaying && app.overlayEnabled() != followingOverlay) followLyrics()
        }
    }
    private val outputs by lazy { OutputProfiles(app.prefs) }
    private var pendingOutput: Job? = null
    private val observer = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
        when {
            key?.startsWith("output.") == true -> {
                pendingOutput?.cancel()
                pendingOutput = scope.launch {
                    delay(280)
                    updateOutput()
                }
            }
            key in setOf(CAR_KEY,MEDIA_LYRICS,OVERLAY_LYRICS,"lrclib") -> followLyrics()
        }
    }

    private fun updateOutput(initial: Boolean = false, routeChangedOnly: Boolean = false) {
        val output = app.output
        val route = output.detectRoute() ?: output.route.value
        if (routeChangedOnly && route == output.route.value) return
        output.appliedRoute = if (outputs.independent(route)) route else OutputRoute.GENERAL
        val next = output.select(route,outputs.resolve(route))
        val prior = output.profile
        if (!initial && prior == next) return
        output.profile = next
        if (initial || prior.levelDb != next.levelDb) player.volume = next.gain
        if (initial || prior.needsRestart(next)) player.applyEngine(next.engine,!initial)
    }

    private val app get() = application as TideApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: MediaItem? = null
    private var reporting: Emby? = null
    private var last = 0L
    private var started = false

    override fun onCreate() {
        super.onCreate()
        network.start()
        val source = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(app.client))
        player = ExoPlayer.Builder(this, app.output.renderers(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, app.buffer.playback { app.api?.account?.keyId.orEmpty() }))
                .setLoadErrorHandlingPolicy(PlaybackRetry()))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO).build(), true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(true).build()
        player.addAnalyticsListener(monitor)
        app.output.attach(player)
        updateOutput(true)
        car = CarPlayer(player)
        app.prefs.registerOnSharedPreferenceChangeListener(observer)
        // An overlay permission can change while the settings screen is closed.
        runCatching {
            getSystemService(AppOpsManager::class.java)?.startWatchingMode(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,packageName,overlayAccess)
        }
        player.addListener(this)
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, car).setSessionActivity(intent)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader(DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get(), source)))
            .build()
        app.widgets.lyricPresenceChanged = ::followLyrics
        app.controls.bind(player)
        scope.launch { app.buffer.follow(player,network.link) }
        scope.launch {
            // Picks up Android's media output switcher even if both devices
            // stay connected. Ignore unavailable routes while a sink restarts.
            while (isActive) {
                delay(700)
                updateHeadroom(player)
                if (player.isPlaying && pendingOutput?.isActive != true) updateOutput(routeChangedOnly = true)
            }
        }
        scope.launch {
            var seconds = 0
            while (isActive) {
                delay(1000)
                if (player.isPlaying) {
                    last = player.currentPosition
                    if (++seconds >= 10) {
                        send("TimeUpdate")
                        app.controls.checkpoint(player)
                        seconds = 0
                    }
                }
            }
        }
    }

    private fun send(action: String) {
        val item = active ?: return
        val api = reporting ?: return
        val key = item.mediaMetadata.extras?.getString("session") ?: return
        if (!started) return
        val position = last
        val paused = !player.playWhenReady
        app.submit { api.report(item.mediaId, key, action, position, paused) }
    }

    private fun finish() {
        if (started) send("Stop")
        started = false
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK && oldPosition.mediaItemIndex == newPosition.mediaItemIndex) {
            last = newPosition.positionMs
            send("TimeUpdate")
        } else last = oldPosition.positionMs
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        reconnect?.cancel()
        finish()
        last = 0
        app.embedded.value = null
        app.songLyrics.offset = 0L
        active = mediaItem
        reporting = app.api
        followLyrics()
        startIfPlaying()
    }

    private fun followLyrics() {
        lyricJob?.cancel()
        car.show(null)
        floating.hide()
        followingOverlay = false
        app.widgets.showLyrics(null)
        val item = active ?: return
        val server = reporting ?: return
        if (!player.isPlaying) return
        val vehicle = app.prefs.getBoolean(CAR_KEY,false)
        val notification = app.prefs.getBoolean(MEDIA_LYRICS,false)
        followingOverlay = app.overlayEnabled()
        if (!(vehicle || notification || followingOverlay || app.widgets.hasLyrics)) return
        val song = item.entry()
        val key = "${server.account.keyId}|${song.id}"
        lyricJob = scope.launch {
            var requested = false
            var lastTag: Embedded? = null
            while (isActive && active == item && player.isPlaying && app.api === server) {
                val project = notification || (vehicle && app.output.bluetoothActive())
                val needed = project || followingOverlay || app.widgets.hasLyrics
                val lyrics = app.songLyrics.cache.get(key)
                val tag = app.embedded.value
                if (needed && lyrics?.timed != true && (!requested || tag != lastTag)) {
                    requested = true
                    lastTag = tag
                    val online = app.prefs.getBoolean("lrclib",false)
                    launch(Dispatchers.Default) {
                        try { app.songLyrics.resolve(server,song,tag,online) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { /* Leave normal track metadata in place. */ }
                    }
                }
                val at = player.currentPosition + app.songLyrics.offset
                car.show(if (project) lyrics?.carLine(at) else null)
                if (followingOverlay || app.widgets.hasLyrics) {
                    val line = lyrics?.desktopLine(at)
                    if (followingOverlay) {
                        floating.show(line)
                        if (floating.blocked) {
                            followingOverlay = false
                            if (!vehicle && !notification && !app.widgets.hasLyrics) break
                        }
                    }
                    if (app.widgets.hasLyrics) app.widgets.showLyrics(line)
                }
                delay(if (needed) 200L else 1000L)
            }
        }
    }

    private fun startIfPlaying() {
        if (!started && player.isPlaying && active != null) {
            started = true
            last = player.currentPosition
            send("Start")
        }
    }

    private fun updateHeadroom(player: Player) {
        app.playbackBusy.value = player.playWhenReady && player.currentMediaItem?.isNetworkAudio == true &&
            (player.playbackState == Player.STATE_BUFFERING ||
                player.isLoading && player.bufferedPosition - player.currentPosition < 8_000)
    }
    override fun onEvents(player: Player, events: Player.Events) = updateHeadroom(player)

    override fun onIsPlayingChanged(isPlaying: Boolean) { startIfPlaying(); followLyrics() }
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) reconnect?.cancel()
        last = player.currentPosition
        send(if (playWhenReady) "Unpause" else "Pause")
    }
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
            if (player.currentMediaItem != null) last = player.currentPosition
            finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun onTracksChanged(tracks: Tracks) {
        val owner = reporting?.account?.keyId ?: return
        val song = active?.mediaId ?: return
        for (group in tracks.groups) for (index in 0 until group.length) {
            val entries = group.getTrackFormat(index).metadata ?: continue
            for (i in 0 until entries.length()) {
                val text = when (val tag = entries[i]) {
                    is androidx.media3.extractor.metadata.flac.VorbisComment ->
                        tag.value.takeIf { tag.key.uppercase() in setOf("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS") }
                    is androidx.media3.extractor.metadata.id3.BinaryFrame ->
                        if (tag.id == "USLT") unsyncedId3(tag.data) else null
                    else -> null
                }
                if (!text.isNullOrBlank() && text.length <= 512_000) {
                    app.embedded.value = Embedded(owner, song, text)
                    return
                }
            }
        }
    }

    // Reopen a different encode at a time position, never at the previous
    // file's byte offset. Exclusions travel with this queue item to bound retries.
    private fun recoverPortal(error: PlaybackException): Boolean {
        if (error.errorCode !in setOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)) return false
        if (error.tlsFailure() || error.transportStatus() in setOf(401,403,404,416,429)) return false
        val item = player.currentMediaItem ?: return false
        val extras = item.mediaMetadata.extras ?: return false
        if (!extras.getString("ccPinned").isNullOrEmpty()) return false
        val key = extras.getString("session") ?: return false
        val failed = PortalRouting.active(key) ?: return false
        val song = item.entry()
        val skip = extras.getStringArrayList("ccSkipped").orEmpty().toSet() + failed
        if (song.portalRoutes.none { it.id !in skip }) return false
        val provider = app.api ?: return false
        val position = player.currentPosition.coerceAtLeast(0L)
        val index = player.currentMediaItemIndex
        scope.launch {
            yield()
            if (player.playerError !== error || player.currentMediaItem != item ||
                index != player.currentMediaItemIndex || app.api !== provider) return@launch
            player.replaceMediaItem(index,provider.media(song,extras.getInt("quality"),skip = skip))
            player.seekTo(index,position)
            player.prepare()
        }
        return true
    }

    // Only an automatic original request may fall back. A deliberate direct
    // request must fail visibly, and the AAC retry never sets autoOriginal.
    private fun recoverUnsupportedOriginal(error: PlaybackException): Boolean {
        if (error.errorCode !in setOf(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)) return false
        val item = player.currentMediaItem ?: return false
        if (item.mediaMetadata.extras?.getBoolean("autoOriginal") != true) return false
        val api = app.api ?: return false
        val song = item.entry()
        val source = if (api.sources.isEmpty()) api else api.routes[song.id.substringBefore(':')] ?: return false
        if (source.local != null || source.account.portalMusic || !source.account.canTranscodeAudio) return false
        val index = player.currentMediaItemIndex
        val position = player.currentPosition.coerceAtLeast(0L)
        scope.launch {
            yield()
            if (player.playerError !== error || item != player.currentMediaItem ||
                index != player.currentMediaItemIndex || app.api !== api) return@launch
            player.replaceMediaItem(index,api.media(song,320000))
            player.seekTo(index,position)
            player.prepare()
        }
        return true
    }

    private fun waitForConnection(error: PlaybackException): Boolean {
        val item = player.currentMediaItem ?: return false
        val key = item.mediaMetadata.extras?.getString("session") ?: return false
        if (network.link.value.validated || !item.isNetworkAudio || !player.playWhenReady ||
            !error.connectionFailure() || retriedSession == key) return false
        reconnect?.cancel()
        val provider = app.api
        reconnect = scope.launch {
            if (!network.link.awaitStableLink() || !network.link.value.validated || player.playerError !== error || player.currentMediaItem != item ||
                !player.playWhenReady || provider !== app.api) return@launch
            retriedSession = key
            // Keep current position (including seek), URI, selected quality and order.
            player.prepare()
        }
        return true
    }

    override fun onPlayerError(error: PlaybackException) {
        if (waitForConnection(error)) return
        if (recoverUnsupportedOriginal(error)) return
        if (recoverPortal(error)) return
        if (error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED &&
            error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) return
        val item = player.currentMediaItem ?: return
        val position = player.currentPosition
        scope.launch {
            // Let ExoPlayer finish dispatching STATE_IDLE before preparing again.
            yield()
            if (player.playerError !== error || item != player.currentMediaItem || !app.output.recover()) return@launch
            player.applyEngine(Engine.TRACK,false)
            player.seekTo(position)
            player.prepare()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onDestroy() {
        finish()
        app.prefs.unregisterOnSharedPreferenceChangeListener(observer)
        runCatching { getSystemService(AppOpsManager::class.java)?.stopWatchingMode(overlayAccess) }
        app.playbackBusy.value = false
        network.close()
        scope.cancel()
        app.buffer.clear(null)
        player.removeAnalyticsListener(monitor)
        app.diagnostics.detach(android.os.SystemClock.elapsedRealtime())
        app.output.attach(null)
        app.widgets.lyricPresenceChanged = null
        app.widgets.showLyrics(null)
        floating.hide()
        app.controls.bind(null)
        player.removeListener(this)
        session.release()
        player.release()
        super.onDestroy()
    }
}
