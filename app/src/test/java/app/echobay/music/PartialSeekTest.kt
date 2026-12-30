@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.datasource.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioTrack
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PartialSeekTest {
    private fun halfWave(): AudioPrefix {
        val rate = 44100
        val size = rate * 4 * 90
        val bytes = ByteBuffer.allocate(44 + size / 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(size + 36)
            put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(2); putInt(rate); putInt(rate * 4); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(size)
            while (hasRemaining()) putShort((position() % 251 - 125).toShort())
        }.array()
        val blocks = (bytes.indices step BLOCK).map { bytes.copyOfRange(it,minOf(it + BLOCK,bytes.size)) }
        return AudioPrefix(blocks,bytes.size.toLong(),size + 44L)
    }

    @Test fun seekWithinHalfCachedTrackCanRenderWhileTheRemainderIsUnavailable() {
        val cached = halfWave()
        val mediaUri = Uri.parse("https://audio.invalid/stream.wav")
        val opens = CopyOnWriteArrayList<Long>()
        val gate = CountDownLatch(1)
        val upstream = object : DataSource {
            override fun getUri(): Uri = mediaUri
            override fun addTransferListener(listener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long {
                opens.add(dataSpec.position)
                try { gate.await() } catch (_: InterruptedException) { throw InterruptedIOException() }
                throw IOException("offline")
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = C.RESULT_END_OF_INPUT
            override fun close() = Unit
        }
        val app = RuntimeEnvironment.getApplication()
        val mime = MimeTypes.AUDIO_RAW
        val raw = MediaCodecInfo.newInstance("c2.android.raw.decoder",mime,mime,null,false,true,false,false,false)
        val renderers = AudioOutput().renderers(app).setMediaCodecSelector { type,_,_ ->
            if (type == mime) listOf(raw) else emptyList()
        }
        val sources = DataSource.Factory { MemoryAudioSource(upstream) { cached } }
        val player = ExoPlayer.Builder(app,renderers).setUsePlatformDiagnostics(false)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources)).build()
        val written = AtomicLong()
        val output = ShadowAudioTrack.OnAudioDataWrittenListener { _,bytes,_ -> written.addAndGet(bytes.size.toLong()) }
        val main = Shadows.shadowOf(Looper.getMainLooper())
        fun await(description: String, ready: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!ready()) {
                player.playerError?.let { throw it }
                check(System.nanoTime() < deadline) {
                    "$description, state=${player.playbackState}, pos=${player.currentPosition}, opens=$opens"
                }
                main.idleFor(8,TimeUnit.MILLISECONDS)
                Thread.yield()
            }
        }
        fun positioned(at: Long) = player.playbackState == Player.STATE_READY &&
            player.currentPosition in at - 10..at + 10 && player.bufferedPosition >= 44000
        try {
            ShadowAudioTrack.addAudioDataListener(output)
            player.setMediaItem(MediaItem.fromUri(mediaUri))
            player.prepare()
            await("prefill") { opens.isNotEmpty() && positioned(0) }
            assertTrue(player.isCurrentMediaItemSeekable)
            val atStart = written.get()
            player.seekTo(30000)
            await("one third") { positioned(30000) && written.get() > atStart }
            assertFalse(player.playWhenReady)
            assertEquals(listOf(cached.size),opens.toList())
            player.play()
            // The shadow output drains instantly. Check advancement, not a transient isPlaying sample.
            await("advancing") { player.playWhenReady && player.currentPosition > 30000 }
            player.pause()
            player.seekTo(35000)
            player.seekTo(37000)
            player.seekTo(38000)
            await("last drag") { positioned(38000) }
            player.seekTo(30000)
            await("rewind") { positioned(30000) }
            assertFalse(player.playWhenReady)
            assertTrue(opens.all { it == cached.size })
        } finally {
            gate.countDown()
            player.release()
            ShadowAudioTrack.removeAudioDataListener(output)
        }
    }
}
