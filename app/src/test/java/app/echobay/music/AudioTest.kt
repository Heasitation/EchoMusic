package app.echobay.music

import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioTest {
    private fun sample(): Buffer {
        val rate = 44100
        val frames = rate * 3
        val wav = Buffer().writeUtf8("RIFF").writeIntLe(36 + frames * 2).writeUtf8("WAVE")
            .writeUtf8("fmt ").writeIntLe(16).writeShortLe(1).writeShortLe(1)
            .writeIntLe(rate).writeIntLe(rate * 2).writeShortLe(2).writeShortLe(16)
            .writeUtf8("data").writeIntLe(frames * 2)
        repeat(frames) { frame -> wav.writeShortLe((600 * sin(frame * 2 * Math.PI * 440 / rate)).toInt()) }
        return wav
    }

    @Test fun sampleRateChangesAndUnknowns() {
        assertEquals("待检测",OutputInfo(streamHz = 48000).conversion)
        assertEquals("未检测到 · 44.1 kHz",OutputInfo(streamHz = 44100,decodedHz = 44100,outputHz = 44100).conversion)
        assertEquals("有 · 44.1 kHz → 48 kHz → 44.1 kHz",
            OutputInfo(streamHz = 44100,decodedHz = 48000,outputHz = 44100).conversion)
        assertEquals("1536 kbps",pcmRate(android.media.AudioFormat.ENCODING_PCM_16BIT,48000,2))
        assertNull(pcmRate(android.media.AudioFormat.ENCODING_INVALID,48000,2))
    }

    @Test fun exoplayerBuffersAudioFromUniversalEndpoint() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav").setBody(sample()))
        server.start()
        val api = Emby(Account(server.url("/music").toString(), "listener", "u", "sample", "phone"))
        val data = OkHttpDataSource.Factory(Network.streamClient { api.account })
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val player = ExoPlayer.Builder(app, app.output.renderers(app)).setMediaSourceFactory(DefaultMediaSourceFactory(data)).build()
        app.output.attach(player)
        try {
            val item = Entry("123", "Test", "Tide", "", null, 3000L, false, "WAV", "Audio", 1)
            player.setMediaItem(api.media(item, 0))
            player.prepare()
            val main = shadowOf(Looper.getMainLooper())
            for (tick in 0 until 250) {
                main.idleFor(Duration.ofMillis(20))
                if ((player.playbackState == Player.STATE_READY && player.bufferedPosition > 0) || player.playerError != null) break
                Thread.sleep(10)
            }
            assertNull(player.playerError)
            assertEquals(Player.STATE_READY, player.playbackState)
            assertEquals(3000L, player.duration)
            assertTrue(player.bufferedPosition > 0)
            player.play()
            for (i in 0..100) {
                main.idleFor(Duration.ofMillis(10))
                if (app.output.snapshot().output.isNotEmpty()) break
                Thread.sleep(8)
            }
            val info = app.output.snapshot()
            assertTrue(info.toString(), info.stream.contains("44.1 kHz"))
            assertEquals("PCM 16 bit · 44.1 kHz · 单声道", info.output)
            assertEquals(44100,info.decodedHz)
            assertEquals(44100,info.outputHz)
            assertEquals("705 kbps",info.pcmBitrate)
            app.output.attach(null)
            assertEquals(OutputInfo(), app.output.snapshot())
            val request = server.takeRequest()
            assertEquals("/music/emby/Audio/123/universal", request.requestUrl!!.encodedPath)
            assertEquals("sample", request.getHeader("X-Emby-Token"))
        } finally {
            player.release()
            server.shutdown()
        }
    }
}
