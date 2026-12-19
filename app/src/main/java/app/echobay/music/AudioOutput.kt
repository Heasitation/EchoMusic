@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.media3.common.Format
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.lang.ref.WeakReference
import androidx.media3.exoplayer.analytics.AnalyticsListener
import android.media.AudioManager
import android.os.Build

internal data class OutputInfo(
    val stream: String = "", val output: String = "", val device: String = "",
    val streamHz: Int = 0, val decodedHz: Int = 0, val outputHz: Int = 0,
    val decoded: String = "", val decoder: String = "", val bitrate: String = "",
    val pcmBitrate: String = "", val buffer: String = "", val product: String = "",
    val engine: String = "", val fallback: String = "",
    val profileName: String = "", val levelDb: Int = 0, val underruns: Int? = null
) {
    val conversion: String get() {
        if (streamHz <= 0 || outputHz <= 0) return "待检测"
        val path = listOf(streamHz, decodedHz, outputHz).filter { it > 0 }
            .fold(mutableListOf<Int>()) { values, hz -> values.apply { if (lastOrNull() != hz) add(hz) } }
        if (path.size == 1) return if (decodedHz > 0) "未检测到 · ${rate(streamHz)}" else "输入输出同采样率"
        return "有 · " + path.joinToString(" → ") { rate(it)!! }
    }
}

internal class AudioOutput {
    @Volatile private var observed = WeakReference<AudioTrack>(null)
    private var source = WeakReference<ExoPlayer>(null)

    @Volatile private var state: EngineState? = null
    @Volatile var profile = OutputProfile()
    private var rejected: OutputProfile? = null
    fun select(route: OutputRoute, desired: OutputProfile): OutputProfile {
        if (route != this.route.value || rejected?.needsRestart(desired) == true) rejected = null
        this.route.value = route
        return if (rejected != null) OutputProfile(levelDb = desired.levelDb) else desired
    }

    // Retry once using the default PCM path. Keep the preference for the next
    // device or service start, without reapplying it on every routing poll.
    fun recover(): Boolean {
        if (rejected != null || (profile.rateHz == 0 && profile.bufferMs == 0)) return false
        rejected = profile
        profile = OutputProfile(levelDb = profile.levelDb)
        return true
    }
    val route = kotlinx.coroutines.flow.MutableStateFlow(OutputRoute.GENERAL)
    var appliedRoute = OutputRoute.GENERAL
    private val mediaAttributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var audio: AudioManager? = null
    private var decoder = ""
    private val analytics = object : AnalyticsListener {
        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                               initializedTimestampMs: Long, initializationDurationMs: Long) {
            decoder = decoderName
        }
        override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
            if (decoder == decoderName) decoder = ""
        }
    }

    // Use Media3's normal track creation, retaining no ownership of the AudioTrack.
    fun renderers(context: Context) = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean): AudioSink {
            val sink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setAudioProcessors(arrayOf(OutputRate { profile }))
                .setAudioTrackBufferSizeProvider(PcmBufferSize { profile })
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider { config, attributes, id ->
                    DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id)
                        .also { observed = WeakReference(it) }
                }.build()
            audio = context.applicationContext.getSystemService(AudioManager::class.java)
            return EngineSink(sink, { profile }) { state = it }
        }
    }

    // MediaController may lose a nested HTTP exception across the session boundary.
    fun playbackError(session: String) = source.get()?.takeIf {
        session.isNotEmpty() && it.currentMediaItem?.mediaMetadata?.extras?.getString("session") == session
    }?.playerError

    fun attach(player: ExoPlayer?) {
        source.get()?.removeAnalyticsListener(analytics)
        player?.addAnalyticsListener(analytics)
        decoder = ""
        state = null
        observed.clear()
        rejected = null
        source = WeakReference(player)
        if (player == null) route.value = OutputRoute.GENERAL
    }

    private fun routed(native: EngineState?): AudioDeviceInfo? = runCatching {
        if (native?.usingNative == true) audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.find { it.id == native.device }
        else observed.get()?.routedDevice
    }.getOrNull()

    // Prefer the playing stream over a list of connected accessories. During
    // reconfiguration an empty route must not briefly restore the default engine.
    fun detectRoute(): OutputRoute? {
        val actual = routed(state)
        if (actual != null) return OutputRoute.from(actual.type)
        if (Build.VERSION.SDK_INT >= 33) {
            val devices = runCatching { audio?.getAudioDevicesForAttributes(mediaAttributes) }.getOrNull()
            if (!devices.isNullOrEmpty()) return devices.map { OutputRoute.from(it.type) }
                .distinct().singleOrNull() ?: OutputRoute.GENERAL
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun bluetoothActive(): Boolean {
        val route = routed(state)
        if (route != null) return OutputRoute.from(route.type) == OutputRoute.BLUETOOTH
        return runCatching { audio?.isBluetoothA2dpOn == true }.getOrDefault(false)
    }

    fun snapshot(): OutputInfo {
        val player = source.get() ?: return OutputInfo()
        if (player.currentMediaItem == null) return OutputInfo()
        val format = player.audioFormat
        val status = state
        val pcm = status?.format
        val input = OutputInfo(stream = streamDescription(format), streamHz = format?.sampleRate ?: 0,
            decoder = decoder, decodedHz = pcm?.sampleRate ?: 0,
            decoded = pcm?.let { outputDescription(it.pcmEncoding,it.sampleRate,it.channelCount) }.orEmpty(),
            bitrate = streamRate(format).orEmpty())
        val native = status?.usingNative == true
        val track = observed.get()?.takeIf { !native && it.state == AudioTrack.STATE_INITIALIZED }
        if (!native && track == null) return input
        val routed = routed(status)
        val route = routed?.type
        val device = when (route) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            null -> this.route.value.takeUnless { it == OutputRoute.GENERAL }?.title.orEmpty()
            else -> OutputRoute.from(route).takeUnless { it == OutputRoute.GENERAL }?.title.orEmpty()
        }
        val hz = track?.sampleRate ?: pcm!!.sampleRate
        val channels = track?.channelCount ?: pcm!!.channelCount
        val encoding = track?.audioFormat ?: pcm!!.pcmEncoding
        val frames = status?.frames?.takeIf { native } ?: runCatching { track!!.bufferSizeInFrames }.getOrDefault(0)
        val offload = Build.VERSION.SDK_INT >= 29 && track?.isOffloadedPlayback == true
        val actual = when {
            native -> status!!.requested.title
            offload -> "Direct · 硬件卸载"
            else -> "AudioTrack"
        }
        val reason = if (status?.requested == Engine.DIRECT && !offload) "Direct · 当前格式或设备未启用硬件卸载"
            else status?.reason?.takeIf { it.isNotEmpty() }?.let { status.requested.title + " · " + it }.orEmpty()
        return input.copy(output = outputDescription(encoding,hz,channels), device = device, outputHz = hz,
            engine = actual, fallback = if (rejected == null) reason else "O01 · 自定义输出失败，已恢复随源采样和自动缓冲",
            profileName = appliedRoute.title, levelDb = profile.levelDb,
            underruns = if (track != null && !offload) runCatching { track.underrunCount }.getOrNull() else null,
            product = routed?.productName?.toString().orEmpty(),
            pcmBitrate = pcmRate(encoding,hz,channels).orEmpty(),
            buffer = if (frames > 0 && hz > 0 && !offload) "$frames 帧 · ${frames*1000L/hz} ms" else "")
    }
}

private fun rate(hz: Int): String? = when {
    hz <= 0 -> null
    hz % 1000 == 0 -> "${hz/1000} kHz"
    else -> "${hz/1000.0} kHz"
}

internal fun pcmRate(encoding: Int, hz: Int, channels: Int): String? {
    if (hz <= 0 || channels <= 0) return null
    val bits = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 8
        AudioFormat.ENCODING_PCM_16BIT -> 16
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 32
        else -> return null
    }
    return "${bits.toLong() * hz * channels / 1000} kbps"
}

private fun streamRate(format: Format?): String? = when {
    format == null -> null
    format.averageBitrate > 0 -> "${format.averageBitrate / 1000} kbps"
    format.sampleMimeType == "audio/raw" -> pcmRate(format.pcmEncoding,format.sampleRate,format.channelCount)
    format.peakBitrate > 0 -> "峰值 ${format.peakBitrate / 1000} kbps"
    else -> null
}

internal fun streamDescription(format: Format?): String {
    if (format == null) return ""
    val codec = when (val mime = format.sampleMimeType) {
        "audio/mp4a-latm" -> "AAC"
        "audio/mpeg" -> "MP3"
        "audio/raw" -> "PCM"
        else -> mime?.substringAfter('/')?.uppercase()
    }
    val bitrate = streamRate(format)
    return listOfNotNull(codec, rate(format.sampleRate),format.channelCount.takeIf { it > 0 }?.let { "$it 声道" }, bitrate).joinToString(" · ")
}

// This is Android's playback track, upstream of any system mixer or Bluetooth codec.
internal fun outputDescription(encoding: Int, hz: Int, channels: Int): String {
    val pcm = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> "PCM 8 bit"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM 16 bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24 bit"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM 32 bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM 32 bit 浮点"
        else -> null
    }
    val layout = when (channels) {
        1 -> "单声道"
        2 -> "立体声"
        in 3..32 -> "$channels 声道"
        else -> null
    }
    return listOfNotNull(pcm,rate(hz),layout).joinToString(" · ")
}
