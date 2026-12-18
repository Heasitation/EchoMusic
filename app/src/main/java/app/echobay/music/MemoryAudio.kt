@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.*

internal const val MB = 1024L * 1024
internal const val BLOCK = 65536

// Chunks avoid allocating a second contiguous copy of a large track.
internal class AudioPrefix(val chunks: List<ByteArray>, val size: Int, val length: Long) {
    fun read(position: Int, dst: ByteArray, offset: Int, count: Int): Int {
        val block = chunks[position / BLOCK]
        val start = position % BLOCK
        val n = minOf(count, block.size - start, size - position)
        block.copyInto(dst,offset,start,start+n)
        return n
    }
}

// Serve cached bytes first, then resume the same Media3 request at the exact byte
// offset. A seek beyond the prefix uses the upstream source directly.
internal class MemoryAudioSource(private val upstream: DataSource,
                                 private val lookup: (Uri) -> AudioPrefix?) : DataSource {
    private var prefix: AudioPrefix? = null
    private var spec: DataSpec? = null
    private var used = 0L
    private var length = C.LENGTH_UNSET.toLong()
    private var network = false

    override fun addTransferListener(listener: TransferListener) = upstream.addTransferListener(listener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        used = 0
        val hit = if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET) lookup(dataSpec.uri) else null
        if (hit == null || dataSpec.position >= hit.size) {
            network = true
            return upstream.open(dataSpec)
        }
        prefix = hit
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
            val n = if (length < 0) readLength else minOf(readLength.toLong(), length - used).toInt()
            val read = cached.read(position.toInt(),buffer,offset,n)
            used += read
            return read
        }
        prefix = null
        network = true
        upstream.open(request.subrange(used))
        return upstream.read(buffer,offset,readLength)
    }

    override fun getUri(): Uri? = if (network) upstream.uri else spec?.uri
    override fun getResponseHeaders(): Map<String,List<String>> =
        if (network) upstream.responseHeaders else emptyMap()

    override fun close() {
        prefix = null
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
