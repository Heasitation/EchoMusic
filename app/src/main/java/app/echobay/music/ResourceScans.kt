package app.echobay.music

import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Only missing counts need a crawl. Use the same encrypted journal and complete
// provider index as the library, yielding ownership to a foreground library scan.
internal class ResourceScans(private val model: MusicModel) {
    private val app = model.getApplication<TideApp>()
    private val slot = Semaphore(1)
    private val jobs = mutableMapOf<String,Job>()
    val status = mutableStateMapOf<String,String>()
    val stopped = mutableStateMapOf<String,Boolean>()
    internal var links: StateFlow<LinkState>? = null

    fun stop(key: String) {
        stopped[key] = true
        jobs[key]?.cancel()
    }

    fun forget(key: String) {
        jobs.remove(key)?.cancel()
        status.remove(key)
        stopped.remove(key)
    }

    suspend fun yieldToLibrary(sources: List<Emby>) {
        sources.forEach { source -> jobs[source.account.keyId]?.cancelAndJoin() }
    }

    fun start(server: Emby, refresh: Boolean) {
        val account = server.account
        val key = account.keyId
        if (key in jobs || account !in model.profiles.saved || server.local != null) return
        if (model.page(Query(Kind.ALL)).scanning && model.api?.leaves?.any { it.account == account } == true) return
        if (!refresh && (stopped[key] == true)) return
        stopped.remove(key)
        status[key] = "排队统计"
        val job = model.viewModelScope.launch(start = CoroutineStart.LAZY) {
            var network: PlaybackNetwork? = null
            try {
                if (links == null) network = PlaybackNetwork(app)
                network?.start()
                val link = links ?: checkNotNull(network).link
                val ready = combine(link,app.playbackBusy) { state,busy ->
                    when {
                        !state.validated && !state.wifi -> "等待网络连接"
                        state.metered -> "等待非计费网络"
                        busy -> "播放缓冲优先，统计已暂停"
                        else -> null
                    }
                }
                var count = 0
                suspend fun gate() {
                    ready.first { reason ->
                        status[key] = reason ?: "正在扫描 · 已读取 $count 首"
                        reason == null
                    }
                }
                if (!refresh && !model.library.journal(server.libraryCacheKey).pending()) {
                    val cached = model.library.readIndex(server.libraryCacheKey)
                    if (cached != null) {
                        model.recordScanCount(account,cached.size)
                        return@launch
                    }
                }
                gate()
                status[key] = "排队统计"
                slot.withPermit {
                    server.scanLibrary(false,model.library,setOf(server.tag),headroom = {
                        withContext(Dispatchers.Main.immediate) { gate() }
                    }).collect { batch ->
                        ensureActive()
                        if (account !in model.profiles.saved) throw CancellationException()
                        count += batch.rows.size
                        if (batch.problem != null) model.countErrors[key] = batch.problem
                        else if (batch.finished) model.recordScanCount(account,count)
                        else status[key] = "正在扫描 · 已读取 $count 首"
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.countErrors[key] = e.userMessage() }
            finally {
                network?.let { runCatching { it.close() } }
                if (jobs[key] === coroutineContext[Job]) {
                    jobs.remove(key)
                    status.remove(key)
                }
            }
        }
        jobs[key] = job
        job.start()
    }
}
