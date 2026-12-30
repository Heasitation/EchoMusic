@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.nio.channels.spi.AbstractInterruptibleChannel
import okhttp3.Call

// Media3 Loader interrupts its thread on seek / track replacement. OkHttpDataSource
// handles interruption while waiting for headers, but a blocking body read can
// otherwise keep the same loader stuck until the socket read timeout.
internal fun playbackHttp(client: Call.Factory): HttpDataSource {
    var current: PlaybackRead? = null
    val upstream = OkHttpDataSource.Factory { request ->
        client.newCall(request).also { checkNotNull(current).attach(it) }
    }.createDataSource()
    return object : HttpDataSource by upstream {
        override fun open(dataSpec: DataSpec): Long {
            val read = PlaybackRead()
            current = read
            // open() also reads and skips bytes if the server ignores Range.
            return read.interruptible { upstream.open(dataSpec) }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            checkNotNull(current).interruptible { upstream.read(buffer,offset,length) }

        override fun close() {
            current = null
            upstream.close()
        }
    }
}

// One channel per open so a late interrupt cannot cancel a subsequent seek.
private class PlaybackRead : AbstractInterruptibleChannel() {
    @Volatile private var call: Call? = null

    fun attach(value: Call) {
        call = value
        if (!isOpen) value.cancel()
    }

    override fun implCloseChannel() {
        call?.cancel()
    }

    inline fun <T> interruptible(block: () -> T): T {
        begin()
        var completed = false
        try {
            return block().also { completed = true }
        } finally {
            end(completed)
        }
    }
}
