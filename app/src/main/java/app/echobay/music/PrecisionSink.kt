@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

// Media3's float path bypasses the Sonic processor. Keep float on the normal
// route, but offer PCM16 to the fixed-rate and native engines and on retry.
internal class PrecisionSink(base: AudioSink, private val pcm16: () -> Boolean) : ForwardingAudioSink(base) {
    private val converter = ToInt16PcmAudioProcessor()
    private var convert = false
    private var pending: ByteBuffer? = null

    private fun needsConversion(format: Format) = format.sampleMimeType == MimeTypes.AUDIO_RAW &&
        Util.isEncodingHighResolutionPcm(format.pcmEncoding) && pcm16()

    override fun getFormatSupport(format: Format) = if (needsConversion(format))
        AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING else super.getFormatSupport(format)

    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        pending = null
        convert = needsConversion(inputFormat)
        if (!convert) return super.configure(inputFormat,specifiedBufferSize,outputChannels)
        converter.configure(AudioProcessor.AudioFormat(inputFormat))
        converter.flush()
        super.configure(inputFormat.buildUpon().setPcmEncoding(C.ENCODING_PCM_16BIT).build(),0,outputChannels)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!convert) return super.handleBuffer(buffer,presentationTimeUs,encodedAccessUnitCount)
        // The sink can consume a partial buffer. Retry that exact slice, without
        // advancing the decoder's buffer until all converted samples were accepted.
        val output = pending ?: run {
            converter.queueInput(buffer.duplicate().order(buffer.order()))
            converter.output.also { pending = it }
        }
        if (!super.handleBuffer(output,presentationTimeUs,encodedAccessUnitCount)) return false
        pending = null
        buffer.position(buffer.limit())
        return true
    }

    override fun flush() {
        pending = null
        if (convert) converter.flush()
        super.flush()
    }

    override fun reset() {
        pending = null
        convert = false
        converter.reset()
        super.reset()
    }

    override fun release() {
        pending = null
        converter.reset()
        super.release()
    }
}
