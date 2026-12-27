@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.Keep
import androidx.media3.common.*
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

internal enum class Engine(val title: String, val hint: String, val native: Boolean = false) {
    TRACK("AudioTrack", "系统标准输出，适合日常播放和蓝牙设备。"),
    AAUDIO("AAudio", "使用 Android 原生音频流，共享输出。", true),
    OPENSL("OpenSL ES", "旧版原生接口，供兼容性测试。", true),
    PCM("Direct PCM", "尝试 AAudio 独占输出，不保证绕过系统重采样。", true),
    DIRECT("Direct", "优先由设备硬件解码压缩音频，支持情况取决于格式和设备。");

    companion object {
        const val KEY = "output.engine"
        fun read(prefs: SharedPreferences) = entries.find { it.name == prefs.getString(KEY, null) } ?: TRACK
    }
}

// Hardware offload is optional. Preserve gapless album playback on routes
// that cannot offload gapless audio; Media3 can use the normal PCM path instead.
internal fun Engine.offloadPreferences(): AudioOffloadPreferences =
    AudioOffloadPreferences.Builder()
        .setAudioOffloadMode(if (this == Engine.DIRECT) AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
            else AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
        .setIsGaplessSupportRequired(this == Engine.DIRECT)
        .build()

internal fun ExoPlayer.applyEngine(engine: Engine, reload: Boolean) {
    val resume = reload && currentMediaItem != null && playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED
    val index = currentMediaItemIndex
    val position = currentPosition
    if (resume) stop()
    // Preferences only. Media3 still checks the decoder, channel layout and current route.
    val formats = if (engine.native) emptyArray() else arrayOf(
        MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_FLAC, MimeTypes.AUDIO_ALAC)
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setPreferredAudioMimeTypes(*formats)
        .setAudioOffloadPreferences(engine.offloadPreferences()).build()
    if (resume) {
        seekTo(index, position)
        prepare()
    }
}

@Keep
internal object NativeAudio {
    val loaded = try { System.loadLibrary("echobay"); true } catch (_: LinkageError) { false }
    external fun open(hz: Int, channels: Int, legacy: Boolean, exclusive: Boolean): Long
    external fun write(pointer: Long, buffer: ByteBuffer, offset: Int, bytes: Int): Int
    external fun consumed(pointer: Long): Long
    external fun device(pointer: Long): Int
    external fun bufferSize(pointer: Long): Int
    external fun volume(pointer: Long, value: Float)
    external fun playing(pointer: Long, value: Boolean)
    external fun close(pointer: Long)
}

internal data class EngineState(val requested: Engine, val format: Format, val reason: String = "",
                                val frames: Int = 0, val device: Int = 0) {
    val usingNative get() = requested.native && reason.isEmpty() && frames > 0
}

// Media3 owns the clock, queue and decoding. JNI is confined to the playback
// thread. Keep the standard sink configured for route loss or unsupported PCM.
internal class EngineSink(base: AudioSink, private val choice: () -> OutputProfile,
                          private val publish: (EngineState?) -> Unit) : ForwardingAudioSink(base) {
    private var profile = OutputProfile()
    private val selected get() = profile.engine
    private var queueFrames = 0
    private var input: Format? = null
    private var eligible = false
    private var attempted = false
    private var ptr = 0L
    private var playing = false
    private var gain = 1f
    private var baseUs = AudioSink.CURRENT_POSITION_NOT_SET
    private var frames = 0L
    private var ended = false
    private var drainedAt = 0L
    private var latencyMs = 0L
    private var lastRead = 0L
    private var progressAt = 0L

    override fun getFormatSupport(format: Format): Int =
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW && choice().let { it.engine.native || it.rateHz > 0 }) AudioSink.SINK_FORMAT_UNSUPPORTED
        else super.getFormatSupport(format)
    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        val next = choice()
        val ok = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW && inputFormat.pcmEncoding == C.ENCODING_PCM_16BIT &&
            inputFormat.channelCount in 1..2 && inputFormat.sampleRate in 8000..192000 && outputChannels == null &&
            inputFormat.encoderDelay == 0 && inputFormat.encoderPadding == 0
        if (ptr != 0L && profile == next && ok && input?.sampleRate == inputFormat.sampleRate &&
            input?.channelCount == inputFormat.channelCount) return
        closeStream()
        profile = next
        input = inputFormat
        eligible = ok
        attempted = false
        publish(EngineState(next.engine,inputFormat))
    }

    private fun fallback(reason: String) {
        closeStream()
        attempted = true
        input?.let { publish(EngineState(selected,it,reason)) }
    }

    private fun open(f: Format) {
        attempted = true
        if (!eligible) return fallback("当前解码格式或无缝裁剪需要系统输出")
        if (playbackParameters != PlaybackParameters.DEFAULT || skipSilenceEnabled)
            return fallback("变速或跳过静音需要系统输出")
        if (!NativeAudio.loaded) return fallback("O02 · 原生音频库不可用")
        ptr = NativeAudio.open(f.sampleRate,f.channelCount,selected == Engine.OPENSL,selected == Engine.PCM)
        if (ptr == 0L) return fallback(if (selected == Engine.PCM) "O03 · 设备未授予独占输出" else "O04 · 设备无法打开此原生音频流")
        val size = NativeAudio.bufferSize(ptr).coerceAtLeast(0)
        latencyMs = (size * 1000L / f.sampleRate).coerceIn(10,300)
        queueFrames = profile.nativeFrames(f.sampleRate)
        publish(EngineState(selected,f,frames = queueFrames + size,device = NativeAudio.device(ptr)))
        NativeAudio.volume(ptr,gain)
        if (playing) NativeAudio.playing(ptr,true)
    }

    private fun readHead(): Long {
        val read = NativeAudio.consumed(ptr)
        val now = SystemClock.elapsedRealtime()
        if (read < 0 || (playing && frames > read && lastRead == read && progressAt != 0L && now - progressAt > 1800)) {
            fallback("O05 · 原生输出已断开或停止响应")
            return -1
        }
        if (!playing || frames == read || read != lastRead || progressAt == 0L) progressAt = now
        lastRead = read
        return read
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val f = input
        if (f != null && selected.native && buffer.hasRemaining()) {
            if (!attempted) open(f)
            val read = if (ptr != 0L) readHead() else -1L
            if (read >= 0) {
                val stride = f.channelCount * 2
                // Cap queued frames without changing the preallocated Oboe ring.
                val available = queueFrames - (frames - read).toInt()
                if (available <= 0) return false
                val bytes = if (buffer.remaining() % stride == 0)
                    NativeAudio.write(ptr,buffer,buffer.position(),minOf(buffer.remaining(),available * stride)) else -1
                if (bytes >= 0) {
                    if (baseUs == AudioSink.CURRENT_POSITION_NOT_SET) baseUs = presentationTimeUs
                    frames += bytes / stride
                    buffer.position(buffer.position()+bytes)
                    ended = false
                    drainedAt = 0L
                    return !buffer.hasRemaining()
                }
                fallback("O06 · 原生音频写入失败")
            }
        }
        return super.handleBuffer(buffer,presentationTimeUs,encodedAccessUnitCount)
    }
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (ptr != 0L && baseUs != AudioSink.CURRENT_POSITION_NOT_SET) {
            val read = readHead()
            if (read >= 0) return baseUs + read * 1_000_000L / input!!.sampleRate
        }
        return super.getCurrentPositionUs(sourceEnded)
    }
    override fun playToEndOfStream() {
        if (ptr == 0L) super.playToEndOfStream() else ended = true
    }
    override fun hasPendingData(): Boolean {
        if (ptr == 0L) return super.hasPendingData()
        val head = readHead()
        if (head < 0) return super.hasPendingData()
        if (head < frames) return true
        if (drainedAt == 0L) drainedAt = SystemClock.elapsedRealtime()
        return frames > 0 && SystemClock.elapsedRealtime() - drainedAt < latencyMs
    }
    override fun isEnded() = if (ptr == 0L) super.isEnded() else ended && !hasPendingData()
    override fun getAudioTrackBufferSizeUs() = if (ptr != 0L) queueFrames * 1_000_000L / input!!.sampleRate + latencyMs * 1000 else super.getAudioTrackBufferSizeUs()
    override fun play() {
        super.play()
        if (ptr != 0L && !playing) NativeAudio.playing(ptr,true)
        progressAt = 0
        playing = true
    }
    override fun pause() {
        super.pause()
        if (ptr != 0L && playing) NativeAudio.playing(ptr,false)
        playing = false
    }
    override fun setVolume(volume: Float) {
        gain = volume.coerceIn(0f,1f)
        super.setVolume(gain)
        if (ptr != 0L) NativeAudio.volume(ptr,gain)
    }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (ptr != 0L && playbackParameters != PlaybackParameters.DEFAULT) fallback("变速需要系统输出")
        super.setPlaybackParameters(playbackParameters)
    }
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        if (ptr != 0L && skipSilenceEnabled) fallback("跳过静音需要系统输出")
        super.setSkipSilenceEnabled(skipSilenceEnabled)
    }
    private fun closeStream() {
        if (ptr != 0L) NativeAudio.close(ptr)
        ptr = 0L
        frames = 0L
        lastRead = 0L
        progressAt = 0L
        drainedAt = 0L
        ended = false
        baseUs = AudioSink.CURRENT_POSITION_NOT_SET
    }
    override fun flush() {
        closeStream()
        attempted = false
        publish(input?.let { EngineState(selected,it) })
        super.flush()
    }
    override fun reset() {
        closeStream()
        input = null
        playing = false
        publish(null)
        super.reset()
    }
    override fun release() {
        closeStream()
        publish(null)
        super.release()
    }
}
