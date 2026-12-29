@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.media.AudioFormat
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.FlacStreamMetadata
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class FlacRendererTest {
    private fun flac(bits: Int): Format {
        // Feed the same STREAMINFO format as Media3's FLAC extractor.
        val header = ByteArray(42)
        "fLaC".toByteArray().copyInto(header)
        header[7] = 34
        ByteBuffer.wrap(header).putInt(8,0x10001000)
            .putInt(18,(44100 shl 12) or (1 shl 9) or ((bits - 1) shl 4))
        return FlacStreamMetadata(header,8).getFormat(header,null)
    }

    private class FormatChanges : SampleStream {
        var next: Format? = null
        override fun isReady() = next != null
        override fun skipData(positionUs: Long) = 0
        override fun maybeThrowError() {}
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, flags: Int): Int {
            holder.format = next ?: return C.RESULT_NOTHING_READ
            next = null
            return C.RESULT_FORMAT_READ
        }
    }

    // Observe the request passed to Android, without decoding samples or opening an output track.
    private fun decoderRequests(name: String, vararg bits: Int): List<Int> {
        val requested = mutableListOf<Int>()
        val mime = MimeTypes.AUDIO_FLAC
        val observer = object : ShadowMediaCodec.CodecConfig.Codec {
            override fun process(input: ByteBuffer, output: ByteBuffer) {}
            override fun onConfigured(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
                requested += format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
        }
        ShadowMediaCodec.addDecoder(name,ShadowMediaCodec.CodecConfig(4096,4096,observer))
        val vendor = name.startsWith("c2.sec.")
        val candidate = MediaCodecInfo.newInstance(name,mime,mime,null,false,true,vendor,false,false)
        val factory = AudioOutput().renderers(RuntimeEnvironment.getApplication())
        // Drive one format per render call, independent of callback scheduling on Android 12+.
        if (bits.size > 1) factory.forceDisableMediaCodecAsynchronousQueueing()
        val renderers = factory.setMediaCodecSelector { type,_,_ -> if (type == mime) listOf(candidate) else emptyList() }
            .createRenderers(Handler(Looper.getMainLooper()),object : VideoRendererEventListener {},
                object : AudioRendererEventListener {},{}, {})
        val audio = renderers.single { it.trackType == C.TRACK_TYPE_AUDIO }
        val input = FormatChanges()
        val formats = bits.map(::flac).toTypedArray()
        try {
            audio.init(0,PlayerId.UNSET,Clock.DEFAULT)
            audio.enable(RendererConfiguration.DEFAULT,formats,input,0,false,false,0,0,MediaPeriodId("track"))
            for (format in formats) {
                input.next = format
                audio.render(0,0)
                assertNull("Renderer did not read the next FLAC format",input.next)
            }
            return requested
        } finally {
            if (audio.state == Renderer.STATE_ENABLED) audio.disable()
            audio.reset()
            renderers.forEach { it.release() }
        }
    }

    @Test fun samsungCdFlacReachesPlatformWithNativePrecision() {
        assertEquals(listOf(AudioFormat.ENCODING_PCM_16BIT),decoderRequests("c2.sec.flac.decoder",16))
        assertEquals(listOf(AudioFormat.ENCODING_PCM_FLOAT),decoderRequests("c2.android.flac.decoder",16))
    }

    @Test fun switchingBetweenHighResolutionAndCdFlacReconfiguresTheDecoder() {
        assertEquals(listOf(AudioFormat.ENCODING_PCM_FLOAT,AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.ENCODING_PCM_FLOAT),decoderRequests("c2.sec.flac.decoder",24,16,24))
    }
}
