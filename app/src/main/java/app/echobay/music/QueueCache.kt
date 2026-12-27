@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.Context
import kotlinx.coroutines.channels.awaitClose
import okhttp3.Call
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.util.UriUtil
import android.app.ActivityManager
import androidx.media3.datasource.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.playlist.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.io.File

internal data class BufferOptions(val mb: Int, val wifiOnly: Boolean)
internal data class PendingAudio(val session: String, val uri: Uri)
internal data class BufferState(val ready: Set<String> = emptySet(), val loading: String? = null, val bytes: Long = 0, val limitMb: Int = 0, val spaceLimited: Boolean = false)

internal fun upcoming(player: Player, count: Int): List<PendingAudio> {
    val timeline = player.currentTimeline
    if (count == 0 || timeline.isEmpty || player.repeatMode == Player.REPEAT_MODE_ONE) return emptyList()
    val current = player.currentMediaItemIndex
    if (current !in 0 until timeline.windowCount) return emptyList()
    var index = current
    val result = mutableListOf<PendingAudio>()
    repeat(count) {
        index = timeline.getNextWindowIndex(index, player.repeatMode, player.shuffleModeEnabled)
        if (index == C.INDEX_UNSET || index == current) return result
        val item = player.getMediaItemAt(index)
        val uri = item.localConfiguration?.uri ?: return@repeat
        val session = item.mediaMetadata.extras?.getString("session") ?: return@repeat
        if (uri.isNetworkAudio) result.add(PendingAudio(session,uri))
    }
    return result
}

// Auto prefetch uses only a prefix. Even a large disk budget must not imply a
// multi-gigabyte speculative transfer. Metered routes have a separate hard cap.
internal fun BufferOptions.prefixBytes(metered: Boolean): Long {
    val kib = when (mb) {
        0 -> 0
        16 -> 128
        32 -> 256
        64 -> 384
        256 -> 448
        512 -> 512
        1024 -> 576
        2048 -> 640
        4096 -> 768
        else -> 256
    }
    return (if (metered) minOf(kib,128) else kib) * 1024L
}

internal fun canWarmNext(playing: Boolean, loading: Boolean, buffered: Long, remaining: Long): Boolean =
    playing && !loading && (remaining < 0 || remaining > 3000) &&
        (buffered >= 12000 || remaining > 3000 && buffered >= remaining)

// Include manifest and nested portal lookups in the same cancellation boundary.
internal class WarmCalls(private val client: OkHttpClient) : Call.Factory {
    private var stopped = false
    private val calls = mutableListOf<Call>()
    override fun newCall(request: Request) = track(client.newCall(
        request.newBuilder().tag(WarmCalls::class.java,this).build()))
    @Synchronized fun track(call: Call): Call {
        if (stopped) call.cancel() else calls.add(call)
        return call
    }
    @Synchronized fun cancel() {
        stopped = true
        calls.forEach { it.cancel() }
        calls.clear()
    }
}

internal class QueueCache(private val app: TideApp, private val client: OkHttpClient = app.client) {
    private val previous = app.prefs.getInt("aheadMB",-1)
    private val wifi = app.prefs.getBoolean("wifiOnly",true)
    private val initial = if (previous == -1 && wifi) MAX_CACHE_MB else previous
    private val options = MutableStateFlow(BufferOptions(app.prefs.getInt("queueLimitMB",initial)
        .coerceIn(-1,MAX_CACHE_MB),wifi))
    val settings = options.asStateFlow()
    private val status = MutableStateFlow(BufferState())
    val state = status.asStateFlow()
    private val lock = Mutex()
    private val background = client.newBuilder().callTimeout(18,TimeUnit.SECONDS).build()
    private val fetch = OkHttpDataSource.Factory(background)
    private val diskFetch = OkHttpDataSource.Factory(client)
    // Created only on the IO dispatcher. Previous process sessions cannot be reused.
    private val folder by lazy {
        File(app.cacheDir,"pending-audio").apply {
            mkdirs()
            listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }
    private val network = OkHttpDataSource.Factory(client)
    private data class Slot(val session: String, val audio: AudioPrefix)
    private val blocks = linkedMapOf<Pair<String,Uri>,Slot>()
    @Volatile private var generation = 0L
    @Volatile private var warming: WarmCalls? = null
    private val changes = MutableStateFlow(0L)
    private var pausedFor: String? = null
    private var lowUntil = 0L

    fun configure(value: BufferOptions) {
        options.value = value
        clear(null)
        measure()
        app.prefs.edit().putInt("queueLimitMB",value.mb).putBoolean("wifiOnly",value.wifiOnly).apply()
    }

    fun playback(owner: () -> String): DataSource.Factory = DataSource.Factory {
        val account = owner()
        MemoryAudioSource(network.createDataSource(),app.output::rememberSize) { uri ->
            synchronized(blocks) { blocks[account to uri]?.audio }
        }
    }

    private fun used() = blocks.values.sumOf { it.audio.size }

    private fun discard(keep: Set<String> = emptySet()) {
        val files = mutableListOf<File>()
        blocks.entries.removeAll { entry ->
            if (entry.value.session in keep) false else {
                entry.value.audio.file?.let { files += it }
                true
            }
        }
        if (files.isNotEmpty()) app.work.launch(Dispatchers.IO) { files.forEach { it.delete() } }
    }

    private fun publish(limit: Int = status.value.limitMb) {
        val sessions = blocks.values.map { it.session }.toSet()
        status.update { it.copy(bytes = used(),limitMb = limit,ready = it.ready.intersect(sessions)) }
    }

    fun measure() {
        if (options.value.mb > 64) {
            status.update { it.copy(limitMb = options.value.mb) }
            return
        }
        val runtime = Runtime.getRuntime()
        val info = ActivityManager.MemoryInfo()
        (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        val spare = if (info.availMem > 0) (info.availMem - info.threshold).coerceAtLeast(0L) else runtime.maxMemory()
        synchronized(blocks) {
            val limit = safeBudget(options.value.mb,runtime.maxMemory(),
                runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory() + used(),spare,
                info.lowMemory || android.os.SystemClock.elapsedRealtime() < lowUntil)
            if (limit != status.value.limitMb) {
                generation++
                while (used() > limit * MB && blocks.isNotEmpty()) blocks.remove(blocks.keys.last())
                publish(limit)
            }
        }
    }

    fun pressure() {
        warming?.cancel()
        lowUntil = android.os.SystemClock.elapsedRealtime() + 30_000
        if (options.value.mb <= 64) {
            clear(null)
            measure()
        } else generation++
    }

    fun clear(session: String?) {
        warming?.cancel()
        synchronized(blocks) {
            generation++
            pausedFor = session
            discard()
            status.value = BufferState(limitMb = status.value.limitMb)
            changes.value = generation
        }
    }

    private fun manifest(uri: Uri, calls: WarmCalls?): HlsPlaylist? {
        val req = Request.Builder().url(uri.toString()).build()
        return (calls ?: background).newCall(req).execute().use { response ->
            val body = response.body ?: return@use null
            if (!response.isSuccessful || body.source().request(if (calls == null) 512001L else 65537L)) return@use null
            HlsPlaylistParser().parse(uri, body.byteStream())
        }
    }

    private fun parts(uri: Uri, calls: WarmCalls?): List<Uri> {
        if (uri.lastPathSegment?.endsWith(".m3u8",true) != true) return listOf(uri)
        fun local(other: Uri) = other.scheme == uri.scheme && other.authority == uri.authority
        val first = manifest(uri,calls)
        val list = if (first is HlsMultivariantPlaylist) {
            val variant = first.variants.firstOrNull()?.url?.takeIf(::local) ?: return emptyList()
            manifest(variant,calls)
        } else first
        if (list !is HlsMediaPlaylist) return emptyList()
        return list.segments.take(if (calls == null) 3 else 1).flatMap { listOfNotNull(it.initializationSegment,it) }
            .filter { !it.hasGapTag && it.byteRangeOffset == 0L && it.fullSegmentEncryptionKeyUri == null }
            .map { UriUtil.resolveToUri(list.baseUri,it.url) }.filter(::local).distinct()
    }

    // Disk mode streams through one 64 KiB buffer. Never allocate a track-sized
    // array or narrow a file offset, budget or byte count to a signed Int.
    private suspend fun stage(source: DataSource, length: Long, max: Long, disk: Boolean, epoch: Long): AudioPrefix? {
        val file = if (disk) File.createTempFile("audio-", ".part", folder) else null
        val chunks = mutableListOf<ByteArray>()
        val chunk = ByteArray(BLOCK)
        var written = 0L
        var ended = false
        var keep = false
        val before = synchronized(blocks) { used() }
        try {
            file?.outputStream().use { out ->
                while (written < max && !ended) {
                    currentCoroutineContext().ensureActive()
                    if (generation != epoch) return null
                    if (disk && written % MB == 0L) {
                        if (folder.usableSpace < DISK_RESERVE + MB) {
                            status.update { it.copy(spaceLimited = true) }
                            break
                        }
                        status.update { it.copy(bytes = before + written) }
                    }
                    val target = minOf(BLOCK.toLong(),max-written).toInt()
                    var fill = 0
                    while (fill < target) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(chunk,fill,target-fill)
                        if (count == C.RESULT_END_OF_INPUT) { ended = true; break }
                        fill += count
                    }
                    if (fill > 0) {
                        if (out != null) out.write(chunk,0,fill) else chunks += chunk.copyOf(fill)
                        written += fill
                    }
                }
            }
            if (written == 0L || generation != epoch) return null
            keep = true
            return AudioPrefix(chunks,written,if (ended) written else length,file)
        } finally {
            if (!keep) file?.delete()
            if (generation == epoch) status.update { it.copy(bytes = before) }
        }
    }

    internal suspend fun buffer(owner: String, uri: Uri, session: String = uri.toString(),
                                capacity: Long = state.value.limitMb * MB,
                                epoch: Long = generation, calls: WarmCalls? = null,
                                prefixLimit: Long = Long.MAX_VALUE): Long = withContext(Dispatchers.IO) {
        if (!uri.isNetworkAudio) return@withContext 0L
        lock.withLock {
            var loaded = 0L
            val config = options.value
            val disk = config.mb > 64
            val bound = minOf(capacity, state.value.limitMb * MB)
            val occupied = synchronized(blocks) { used() }
            if (bound <= occupied || epoch != generation) return@withLock 0L
            val available = if (disk) minOf(bound-occupied,storageBudget(config.mb,folder.usableSpace,occupied))
                else bound-occupied
            if (disk) status.update { it.copy(spaceLimited = available < MB && bound-occupied >= MB) }
            if (available <= 0) return@withLock 0L
            val allowance = minOf(available, bound/2, prefixLimit)
            for (part in parts(uri,calls)) {
                ensureActive()
                if (loaded >= allowance || epoch != generation) break
                val key = owner to part
                val saved = synchronized(blocks) { blocks[key] }
                if (saved != null) {
                    loaded += saved.audio.size
                    continue
                }
                val source = (if (calls != null) OkHttpDataSource.Factory(calls)
                    else if (disk) diskFetch else fetch).createDataSource()
                try {
                    val spec = if (calls == null) DataSpec(part) else DataSpec.Builder().setUri(part)
                        .setHttpRequestHeaders(mapOf("Range" to "bytes=0-${allowance-loaded-1}")).build()
                    val length = source.open(spec)
                    val range = source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range",true) }
                        ?.value?.firstOrNull()
                    if (range != null && !range.startsWith("bytes 0-",true)) break
                    val mime = source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type",true) }
                        ?.value?.firstOrNull().orEmpty()
                    if (mime.startsWith("text/") || mime.contains("json") || mime.contains("mpegurl",true)) break
                    val max = minOf(allowance-loaded, if (length >= 0) length else Long.MAX_VALUE)
                    val audio = stage(source,resourceSize(spec,length,source.responseHeaders).takeIf { it > 0 } ?: -1L,max,disk,epoch) ?: break
                    val accepted = synchronized(blocks) {
                        if (isActive && generation == epoch && used() + audio.size <= bound) {
                            blocks[key] = Slot(session,audio)
                            loaded += audio.size
                            publish()
                            true
                        } else false
                    }
                    if (!accepted) audio.file?.delete()
                } finally { source.close() }
            }
            loaded
        }
    }

    internal suspend fun warm(owner: String, item: PendingAudio, limit: Long, epoch: Long = generation): Long =
        coroutineScope {
            val calls = WarmCalls(background)
            warming = calls
            // Coroutine cancellation alone cannot interrupt OkHttp's blocking body read.
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { calls.cancel() }
            }
            try {
                buffer(owner,item.uri,item.session,epoch = epoch,calls = calls,prefixLimit = limit)
            } catch (failure: java.io.IOException) {
                // OkHttp reports Call.cancel() as an IOException. Propagating it
                // as a load failure would also cancel the replacement plan.
                currentCoroutineContext().ensureActive()
                throw failure
            } finally {
                guard.cancel()
                if (warming === calls) warming = null
            }
        }

    private data class Plan(val owner: String, val current: String?, val next: PendingAudio?,
                            val link: LinkState, val generation: Long, val allowed: Boolean)

    // Keep Media3 in charge of active loading. Reuse the same prefix that will
    // satisfy playback and seeks, with no second parallel playlist preloader.
    suspend fun follow(player: Player, links: StateFlow<LinkState>) {
        val events = callbackFlow {
            var tick = 0
            val poll = PlaybackPoll(this,500) {
                if (++tick % 8 == 0) measure()
                trySend(Unit)
            }
            fun changed() {
                poll.update(player.isPlaying)
                trySend(Unit)
            }
            val listener = object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.contains(Player.EVENT_IS_PLAYING_CHANGED) && player.isPlaying) {
                        tick = 0
                        measure()
                    }
                    changed()
                }
            }
            player.addListener(listener)
            measure()
            changed()
            awaitClose { poll.update(false); player.removeListener(listener) }
        }.conflate()
        var failed: Plan? = null
        combine(events,links,changes) { _,link,_ ->
            val current = player.currentMediaItem?.mediaMetadata?.extras?.getString("session")
            val account = app.api?.account
            val allowed = current != null && account != null && current != pausedFor &&
                state.value.limitMb > 0 && android.os.SystemClock.elapsedRealtime() >= lowUntil &&
                link.permits(options.value.wifiOnly) && canWarmNext(player.isPlaying,player.isLoading,
                    player.bufferedPosition - player.currentPosition,player.duration - player.currentPosition)
            val next = if (current == null) null else upcoming(player,1).singleOrNull()
            Plan(account?.keyId.orEmpty(),current,next,link,generation,allowed)
        }.distinctUntilChanged().collectLatest { plan ->
            synchronized(blocks) {
                discard(setOfNotNull(plan.current,plan.next?.session))
                publish()
            }
            val next = plan.next ?: return@collectLatest
            if (!plan.allowed || plan == failed || next.session in status.value.ready) return@collectLatest
            delay(350)
            if (generation != plan.generation || plan.owner != app.api?.account?.keyId ||
                plan.link != links.value || !player.isPlaying || player.isLoading ||
                next != upcoming(player,1).singleOrNull()) return@collectLatest
            status.update { it.copy(loading = next.session) }
            try {
                val bytes = warm(plan.owner,next,options.value.prefixBytes(plan.link.metered),plan.generation)
                if (bytes > 0 && generation == plan.generation)
                    status.update { it.copy(ready = it.ready + next.session) }
                else failed = plan
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = plan }
            finally { status.update { it.copy(loading = null) } }
        }
    }
}
