@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import androidx.media3.common.C
import androidx.media3.datasource.*

internal const val MB = 1024L * 1024
internal const val BLOCK = 65536

internal const val MAX_CACHE_MB = 4096
internal const val DISK_RESERVE = 512L * MB

internal fun storageBudget(requested: Int, free: Long, used: Long): Long =
    minOf((requested.coerceIn(0,MAX_CACHE_MB) * MB - used).coerceAtLeast(0),
        (free - DISK_RESERVE).coerceAtLeast(0))

// Use one prefix per resource. A disk reader holds its own file descriptor, so
// eviction or clearing the queue cannot interrupt a read already in progress.
internal class AudioPrefix(val chunks: List<ByteArray>, val size: Long, val length: Long,
                           val file: File? = null) {
    fun readMemory(position: Int, dst: ByteArray, offset: Int, count: Int): Int {
        val block = chunks[position / BLOCK]
        val start = position % BLOCK
        val n = minOf(count, block.size - start)
        block.copyInto(dst,offset,start,start+n)
        return n
    }
}

internal class MemoryAudioSource(private val upstream: DataSource,
                                 private val onSize: (String,Long) -> Unit = { _,_ -> },
                                 private val lookup: (Uri) -> AudioPrefix?) : DataSource {
    private var prefix: AudioPrefix? = null
    private var reader: RandomAccessFile? = null
    private var spec: DataSpec? = null
    private var used = 0L
    private var length = C.LENGTH_UNSET.toLong()
    private var network = false

    override fun addTransferListener(listener: TransferListener) = upstream.addTransferListener(listener)

    private fun releasePrefix() {
        prefix = null
        runCatching { reader?.close() }
        reader = null
    }

    private fun connect(request: DataSpec): Long {
        releasePrefix()
        network = true
        val spec = request.subrange(used)
        val opened = upstream.open(spec)
        val bytes = resourceSize(spec,opened,upstream.responseHeaders)
        report(spec.uri,bytes)
        return opened
    }

    private fun report(uri: Uri, bytes: Long) {
        if (bytes <= 0 || uri.lastPathSegment !in listOf("universal","stream","portal-stream")) return
        uri.getQueryParameter("PlaySessionId")?.takeIf { it.isNotEmpty() }?.let { onSize(it,bytes) }
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        used = 0
        val hit = if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET) lookup(dataSpec.uri) else null
        if (hit == null || dataSpec.position >= hit.size) return connect(dataSpec)
        if (hit.file != null) {
            try {
                reader = RandomAccessFile(hit.file,"r")
                reader!!.seek(dataSpec.position)
            } catch (_: IOException) { return connect(dataSpec) }
        }
        prefix = hit
        report(dataSpec.uri,hit.length)
        length = when {
            hit.length < 0 -> dataSpec.length
            dataSpec.length < 0 -> hit.length - dataSpec.position
            else -> minOf(hit.length - dataSpec.position, dataSpec.length)
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (network) return upstream.read(buffer,offset,readLength)
        if (length >= 0 && used >= length) return C.RESULT_END_OF_INPUT
        val request = checkNotNull(spec)
        val position = request.position + used
        val cached = checkNotNull(prefix)
        if (position < cached.size) {
            val n = minOf(readLength.toLong(), cached.size - position, if (length < 0) Long.MAX_VALUE else length-used).toInt()
            val read = try {
                reader?.read(buffer,offset,n) ?: cached.readMemory(position.toInt(),buffer,offset,n)
            } catch (_: IOException) { -1 }
            if (read > 0) {
                used += read
                return read
            }
        }
        connect(request)
        return upstream.read(buffer,offset,readLength)
    }

    override fun getUri(): Uri? = if (network) upstream.uri else spec?.uri
    override fun getResponseHeaders(): Map<String,List<String>> =
        if (network) upstream.responseHeaders else emptyMap()

    override fun close() {
        releasePrefix()
        spec = null
        if (network) {
            network = false
            upstream.close()
        }
    }
}

internal fun safeBudget(requested: Int, maxHeap: Long, heapFree: Long, deviceFree: Long, low: Boolean): Int {
    if (requested == 0 || low) return 0
    val ceiling = minOf(maxHeap / 5, heapFree / 3, deviceFree / 12) / MB
    val target = if (requested < 0) 48 else requested.coerceAtMost(64)
    return listOf(64,48,32,16,8,4,2).firstOrNull { it <= target && it <= ceiling } ?: 0
}

// Only a full resource or an explicit range total can be used for a file average.
internal fun resourceSize(spec: DataSpec, opened: Long, headers: Map<String,List<String>>): Long {
    fun header(key: String) = headers.entries.firstOrNull { it.key.equals(key,true) }?.value?.firstOrNull()
    val mime = header("Content-Type").orEmpty().lowercase()
    if (mime.startsWith("text/") || "json" in mime || "mpegurl" in mime || "mp2t" in mime ||
        spec.httpMethod != DataSpec.HTTP_METHOD_GET || !header("Content-Encoding").orEmpty().let {
            it.isBlank() || it.equals("identity",true)
        }) return 0
    header("Content-Range")?.let {
        return HttpUtil.getDocumentSize(it).coerceAtLeast(0)
    }
    return if (spec.position == 0L && spec.length < 0) opened.coerceAtLeast(0) else 0L
}
