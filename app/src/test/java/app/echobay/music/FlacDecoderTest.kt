@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.media.AudioFormat
import android.media.MediaFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class FlacDecoderTest {
    private fun flac(bits: Int): Format {
        val header = ByteArray(42)
        "fLaC".toByteArray().copyInto(header)
        header[7] = 34
        ByteBuffer.wrap(header).putInt(18,(44100 shl 12) or (1 shl 9) or ((bits - 1) shl 4))
        return Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).setSampleRate(44100)
            .setChannelCount(2).setInitializationData(listOf(header)).build()
    }

    private fun configure(format: Format, decoder: String = "c2.sec.flac.decoder", fixedRate: Boolean = false): MediaFormat {
        val app = RuntimeEnvironment.getApplication()
        val sink = PrecisionSink(DefaultAudioSink.Builder(app).setEnableFloatOutput(true).build()) { fixedRate }
        val renderer = object : MediaCodecAudioRenderer(app,MediaCodecSelector.DEFAULT,null,null,sink) {
            fun request(mime: String) = getMediaFormat(format,mime,65536,-1f)
        }
        try {
            val mime = requireNotNull(format.sampleMimeType)
            val codec = MediaCodecInfo.newInstance(decoder,mime,mime,null,false,true,true,false,false)
            val request = renderer.request(mime)
            if (!fixedRate) assertEquals(AudioFormat.ENCODING_PCM_FLOAT,request.getInteger(MediaFormat.KEY_PCM_ENCODING))
            val config = MediaCodecAdapter.Configuration.createForAudioDecoding(codec,request,format,null,null)
            config.matchFlacPrecision()
            return request
        } finally {
            sink.release()
        }
    }

    @Test fun samsungCdFlacRequestsItsOriginalPrecisionBeforeDecoding() {
        val request = configure(flac(16))
        assertEquals(AudioFormat.ENCODING_PCM_16BIT,request.getInteger(MediaFormat.KEY_PCM_ENCODING))
        assertEquals(44100,request.getInteger(MediaFormat.KEY_SAMPLE_RATE))
        assertEquals(2,request.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
    }

    @Test fun otherDecodersHigherPrecisionAndUnknownHeadersKeepMedia3Requests() {
        val cd = flac(16)
        val requests = listOf(configure(cd,"c2.android.flac.decoder"),configure(flac(24)),configure(flac(32)),
            configure(cd.buildUpon().setInitializationData(listOf(ByteArray(20))).build()),
            configure(cd.buildUpon().setSampleMimeType(MimeTypes.AUDIO_AAC).build()))
        requests.forEach { assertEquals(AudioFormat.ENCODING_PCM_FLOAT,it.getInteger(MediaFormat.KEY_PCM_ENCODING)) }
    }

    @Test fun fixedRateDoesNotAskForFloatOrNeedASecondOverride() {
        assertFalse(configure(flac(16),fixedRate = true).containsKey(MediaFormat.KEY_PCM_ENCODING))
    }
}
