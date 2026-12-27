package app.echobay.music

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

internal data class DownloadSong(val source: Emby, val row: Entry, val searchContext: Emby? = null) {
    // applyLines replaces source.account in place. Validate the same snapshot used by the call.
    val owner = source.account
    val key = source.tag + ":" + row.id
    private val extension = row.format.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
    val name = listOf(row.artist,row.title).filter(String::isNotBlank).joinToString(" - ")
        .map { if (it in "/\\:*?\"<>|" || it.isISOControl()) '_' else it }.joinToString("")
        .take(60).trim(' ','.').ifEmpty { "Music" } + (extension?.let { ".$it" } ?: "")
    val mime get() = extension?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
        ?.takeIf { it.startsWith("audio/") } ?: "audio/*"

    fun call(): Call {
        require(source.local == null && source.sources.isEmpty() && row.type == "Audio" &&
            row.id.matches(Regex("[A-Za-z0-9_-]+"))) { "此歌曲不能下载" }
        val url = owner.endpoint + "/emby/Items/${row.id}/Download"
        return Network.download.newCall(Request.Builder().url(url)
            .header("X-Emby-Token",owner.token).header("Accept-Encoding","identity").build())
    }
}

private inline fun <T> writeDownload(block: () -> T): T = try { block() }
catch (_: IOException) { throw ApiFailure(Issue("F07","无法保存歌曲，请检查存储空间和位置")) }

// Use the server's download permission check. Never fall back to an Audio stream or cache.
internal fun copyOriginal(call: Call, expected: Long, open: (String?) -> OutputStream,
                          progress: (Long,Long) -> Unit): Long = call.execute().use { response ->
    when (response.code) {
        401 -> throw ApiFailure(401,"登录已过期，请重新登录")
        403 -> throw ApiFailure(403,"服务商未允许下载这首歌")
        404,405 -> throw ApiFailure(response.code,"歌曲不存在或服务商未开放下载")
        200 -> Unit
        else -> throw ApiFailure(httpIssue(response.code,"未收到完整的下载响应"),response.code)
    }
    val body = response.body ?: throw ApiFailure(Issue("DL01","服务商没有返回音频文件"))
    val type = body.contentType()
    if (type != null && type.type != "audio" && type.subtype !in
        setOf("octet-stream","ogg","x-flac","x-download","force-download"))
        throw ApiFailure(Issue("DL01","服务商没有返回音频文件"))
    val length = body.contentLength()
    if (length == 0L || (length > 0 && expected > 0 && expected != length))
        throw ApiFailure(Issue("DL02","下载大小与原文件不符"))
    val total = if (length > 0) length else expected
    val input = body.byteStream()
    val buffer = ByteArray(65536)
    var count = 0L
    var last = 0L
    val prefix = try { response.peekBody(256).string().trimStart() }
    catch (_: java.net.ProtocolException) { throw ApiFailure(Issue("DL03","文件不完整，请重试")) }
    if (prefix.isEmpty() || prefix.startsWith("<") || prefix.startsWith("{"))
        throw ApiFailure(Issue("DL01","服务商没有返回音频文件"))
    val out = writeDownload { open(type?.takeIf { it.type == "audio" }?.toString()?.substringBefore(';')) }
    Closeable { writeDownload { out.close() } }.use {
        while (true) {
            if (call.isCanceled()) throw CancellationException()
            val n = try { input.read(buffer) }
            catch (_: java.net.ProtocolException) { throw ApiFailure(Issue("DL03","文件不完整，请重试")) }
            if (n < 0) break
            writeDownload { out.write(buffer,0,n) }
            count += n
            if (System.nanoTime() - last >= 200_000_000) {
                progress(count,total)
                last = System.nanoTime()
            }
        }
        if (count == 0L || total > 0 && total != count) throw ApiFailure(Issue("DL03","文件不完整，请重试"))
    }
    count
}

internal class SongDownloads(private val model: MusicModel) {
    private val app = model.getApplication<TideApp>()
    private val slots = Semaphore(2)
    private val jobs = mutableMapOf<String,Pair<Job,Call>>()
    val status = mutableStateMapOf<String,String>()

    fun cancel(key: String) { jobs[key]?.let { (job,call) -> job.cancel(); call.cancel() } }
    fun cancelAll() { jobs.keys.toList().forEach(::cancel) }
    fun removeSource(tag: String) {
        jobs.keys.filter { it.startsWith("$tag:") }.forEach(::cancel)
    }

    private fun saved(song: DownloadSong): Boolean {
        if (song.owner in model.profiles.saved) return true
        model.toast("DL06 · 登录或线路已变更，请重新选择歌曲下载")
        return false
    }

    // A rejected or duplicate action owns no job. Keep the exact handle even if IO finishes immediately.
    fun start(song: DownloadSong, chosen: Uri? = null): Job? {
        // A document picker may return after the user has switched sources.
        if (!model.viewModelScope.isActive || !saved(song)) return null
        // Search can explicitly select a saved source outside the active library.
        val active = model.api
        val current = if (song.searchContext != null) active === song.searchContext
            else active?.leaves?.any { it.account == song.owner } == true
        if (!current) {
            model.toast("DL06 · 来源已切换，请重新选择歌曲下载")
            return null
        }
        val key = song.key
        if (key in jobs) return null
        val call = try { song.call() } catch (e: IllegalArgumentException) {
            model.toast("DL04 · 此歌曲不能下载"); return null
        }
        val resolver = app.contentResolver
        status[key] = "等待下载"
        val job = model.viewModelScope.launch(start = CoroutineStart.LAZY) {
            var pending: Uri? = null
            var finishedWriting = false
            try {
                slots.withPermit {
                    // Queued downloads survive browsing elsewhere, but not a replaced session.
                    if (!saved(song)) return@withPermit
                    status[key] = "连接中"
                    val bytes = withContext(Dispatchers.IO) {
                        val size = copyOriginal(call,song.row.signal.bytes,{ type ->
                            if (Build.VERSION.SDK_INT >= 29 && chosen == null)
                                pending = resolver.createSong(song,type ?: song.mime)
                            resolver.openOutputStream(chosen ?: pending ?: throw IOException(),"w") ?: throw IOException()
                        }) { count,total ->
                            ensureActive()
                            val value = fileSize(count) + if (total > 0) " / ${fileSize(total)}" else ""
                            app.mainExecutor.execute {
                                if (jobs[key]?.second === call && !call.isCanceled()) status[key] = value
                            }
                        }
                        ensureActive()
                        finishedWriting = true
                        if (Build.VERSION.SDK_INT >= 29 && chosen == null) {
                            val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING,0) }
                            if (writeDownload { resolver.update(pending!!,values,null,null) } != 1)
                                throw ApiFailure(Issue("DL07","无法确认保存结果，请先查看本地音乐再重试"))
                            pending = null
                        }
                        size
                    }
                    val where = if (chosen == null) "Music/EchoMusic" else "所选位置"
                    model.toast("已保存至 $where · ${fileSize(bytes)}")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (isActive) model.toast(e.issue(Issue("DL05","下载失败，请检查网络和存储空间")).text)
            } finally {
                // Returning from IO can throw cancellation even after deletion succeeded.
                // Always release the key on Main so the same track can be retried.
                try {
                    // MediaStore may commit before its reply is lost or the caller cancels.
                    // Let the provider check pending state atomically with the deletion.
                    if (finishedWriting) {
                        model.phone.local?.invalidate()
                        model.api?.leaves?.forEach { it.local?.invalidate() }
                    }
                    pending?.let { uri -> withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { resolver.delete(uri,"${MediaStore.Audio.Media.IS_PENDING} = 1",null) }
                    } }
                } finally {
                    jobs.remove(key)
                    status.remove(key)
                }
            }
        }
        jobs[key] = job to call
        job.invokeOnCompletion { call.cancel() }
        job.start()
        return job
    }
}

@androidx.annotation.RequiresApi(29)
private fun ContentResolver.createSong(song: DownloadSong, type: String): Uri? {
    val values = ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME,song.name)
        put(MediaStore.Audio.Media.MIME_TYPE,type)
        put(MediaStore.Audio.Media.RELATIVE_PATH,Environment.DIRECTORY_MUSIC + "/EchoMusic")
        put(MediaStore.Audio.Media.IS_PENDING,1)
    }
    return insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,values)
}

@Composable internal fun DownloadAction(model: MusicModel, source: Emby, row: Entry, searchContext: Emby? = null) {
    val provider = source.origin(row.id)
    if (provider.local != null || row.type != "Audio") return
    val song = remember(provider,provider.account,row,searchContext) {
        DownloadSong(provider,row.copy(id = source.raw(row.id)),searchContext)
    }
    val downloads = model.downloads
    val status = downloads.status[song.key]
    if (status != null) {
        SheetAction("$status · 取消",Icons.Rounded.Cancel) { downloads.cancel(song.key) }
    } else if (Build.VERSION.SDK_INT >= 29) {
        SheetAction("下载原曲",Icons.Rounded.Download) { downloads.start(song) }
    } else {
        var pending by remember { mutableStateOf<DownloadSong?>(null) }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(song.mime)) { uri ->
            if (uri != null) pending?.let { downloads.start(it,uri) }
            pending = null
        }
        SheetAction("下载原曲",Icons.Rounded.Download) { pending = song; picker.launch(song.name) }
    }
}
