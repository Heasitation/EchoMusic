@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaFormat
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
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
    val profileName: String = "", val levelDb: Int = 0, val underruns: Int? = null,
    val streamBytes: Long = 0L, val streamCodec: String = "",
    val streamGrade: AudioGrade? = null, val spatial: String = "", val atmosPath: String = ""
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
    // Media3 may load the next item before playback advances. Only keep the
    // size under its random playback session id, never a URI or credentials.
    private val sizes = android.util.LruCache<String,Long>(32)
    fun rememberSize(session: String, bytes: Long) {
        if (session.isNotEmpty() && bytes > 0) sizes.put(session,bytes)
    }
    @Volatile private var observed = WeakReference<AudioTrack>(null)
    private var source = WeakReference<ExoPlayer>(null)

    @Volatile private var state: EngineState? = null
    @Volatile var profile = OutputProfile()
    @Volatile private var rejected: OutputProfile? = null
    @Volatile private var floatAttempted = false
    fun select(route: OutputRoute, desired: OutputProfile): OutputProfile {
        if (route != this.route.value || rejected?.needsRestart(desired) == true) rejected = null
        this.route.value = route
        return if (rejected != null) OutputProfile(levelDb = desired.levelDb) else desired
    }

    fun applyProfile(player: ExoPlayer, route: OutputRoute, desired: OutputProfile, initial: Boolean) {
        val prior = profile
        val wasRejected = rejected != null
        val next = select(route,desired)
        // A forced PCM16 conversion is latched by PrecisionSink.configure().
        // Clearing rejection can change precision even when both routes use defaults.
        val restorePrecision = wasRejected && rejected == null && state?.format?.let {
            it.sampleMimeType == MimeTypes.AUDIO_RAW && Util.isEncodingHighResolutionPcm(it.pcmEncoding)
        } == true
        if (!initial && prior == next && !restorePrecision) return
        profile = next
        if (initial || prior.levelDb != next.levelDb) player.volume = next.gain
        if (initial || prior.needsRestart(next) || restorePrecision) player.applyEngine(next.engine,!initial)
    }

    // Retry once using the default PCM path. Keep the preference for the next
    // device or service start, without reapplying it on every routing poll.
    fun recover(): Boolean {
        if (rejected != null || (!floatAttempted && profile.engine == Engine.TRACK &&
                profile.rateHz == 0 && profile.bufferMs == 0)) return false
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
    private var lastReady: Pair<String,OutputInfo>? = null
    private var decoderSession: String? = null
    private var decoder = ""

    private fun AnalyticsListener.EventTime.session(): String? {
        if (windowIndex !in 0 until timeline.windowCount) return null
        return timeline.getWindow(windowIndex,Timeline.Window()).mediaItem.mediaMetadata.extras?.getString("session")
    }

    private val analytics = object : AnalyticsListener {
        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                               initializedTimestampMs: Long, initializationDurationMs: Long) {
            val owner = eventTime.session() ?: return
            if (owner != source.get()?.currentMediaItem?.mediaMetadata?.extras?.getString("session")) return
            decoderSession = owner
            decoder = decoderName
        }
        override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
            if (decoderSession == eventTime.session() && decoder == decoderName) decoder = ""
        }
    }

    // Use Media3's normal track creation, retaining no ownership of the AudioTrack.
    fun renderers(context: Context) = object : DefaultRenderersFactory(context) {
        init {
            setEnableAudioFloatOutput(true)
            setEnableDecoderFallback(true)
        }

        override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
            val delegate = super.getCodecAdapterFactory()
            return MediaCodecAdapter.Factory { config ->
                config.matchFlacPrecision()
                delegate.createAdapter(config)
            }
        }

        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean): AudioSink {
            val sink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setAudioProcessors(arrayOf(OutputRate { profile }))
                .setAudioTrackBufferSizeProvider(PcmBufferSize { profile })
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider { config, attributes, id ->
                    floatAttempted = config.encoding == AudioFormat.ENCODING_PCM_FLOAT
                    DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id)
                        .also { observed = WeakReference(it) }
                }.build()
            audio = context.applicationContext.getSystemService(AudioManager::class.java)
            val precision = PrecisionSink(sink) { rejected != null || profile.rateHz > 0 || profile.engine.native }
            return EngineSink(precision, { profile }) { state = it }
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
        decoderSession = null
        lastReady = null
        state = null
        observed.clear()
        floatAttempted = false
        rejected = null
        source = WeakReference(player)
        if (player == null) {
            sizes.evictAll()
            route.value = OutputRoute.GENERAL
        }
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

    private fun spatialStatus(track: AudioTrack?): String {
        if (Build.VERSION.SDK_INT < 33 || track == null || track.channelCount <= 2 ||
            pcmDepth(track.audioFormat) == null) return ""
        return runCatching {
            val spatializer = audio?.spatializer ?: return ""
            when {
                !spatializer.isAvailable -> "当前设备不可用"
                !spatializer.isEnabled -> "系统已关闭"
                spatializer.canBeSpatialized(mediaAttributes,track.format) -> "系统支持当前多声道格式"
                else -> "当前格式不可用"
            }
        }.getOrDefault("")
    }

    fun snapshot(expectedId: String? = null, expectedSession: String? = null): OutputInfo {
        val player = source.get() ?: return OutputInfo()
        val item = player.currentMediaItem ?: return OutputInfo()
        if (expectedId != null && item.mediaId != expectedId) return OutputInfo()
        val session = item.mediaMetadata.extras?.getString("session")
        if (expectedSession != null && session != expectedSession) return OutputInfo()
        // The playlist moves before the renderer. Keep established values on a
        // rebuffer, but never attribute the preceding stream to a new session.
        return when (player.playbackState) {
            Player.STATE_READY -> readOutput(player,session).also { info ->
                lastReady = session?.let { it to info }
            }
            Player.STATE_BUFFERING, Player.STATE_ENDED ->
                lastReady?.takeIf { it.first == session }?.second ?: OutputInfo()
            else -> OutputInfo()
        }
    }

    private fun readOutput(player: ExoPlayer, session: String?): OutputInfo {
        val bytes = session?.let { sizes.get(it) } ?: 0L
        val format = player.audioFormat ?: player.currentTracks.groups.firstNotNullOfOrNull { group ->
            if (group.type != androidx.media3.common.C.TRACK_TYPE_AUDIO) null
            else (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) }
        } ?: return OutputInfo()
        val status = state
        val pcm = status?.format?.takeIf { it.sampleMimeType == "audio/raw" }
        val complete = streamSignal(format,bytes,player.duration)
        val input = OutputInfo(stream = complete.description,streamHz = complete.hz,
            decoder = if (session == decoderSession) decoder else "",decodedHz = pcm?.sampleRate ?: 0,
            decoded = pcm?.let { outputDescription(it.pcmEncoding,it.sampleRate,it.channelCount) }.orEmpty(),
            bitrate = complete.bitrate,streamBytes = bytes,streamCodec = codecName(format.sampleMimeType).orEmpty(),
            streamGrade = complete.grade)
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
            encodedName(encoding) != null -> "AudioTrack · 压缩直通"
            else -> "AudioTrack"
        }
        val reason = if (status?.requested == Engine.DIRECT && !offload) "Direct · 当前格式或设备未启用硬件卸载"
            else status?.reason?.takeIf { it.isNotEmpty() }?.let { status.requested.title + " · " + it }.orEmpty()
        return input.copy(output = outputDescription(encoding,hz,channels), device = device, outputHz = hz,
            spatial = spatialStatus(track), atmosPath = atmosPath(complete.grade,encoding),
            engine = actual, fallback = if (rejected == null) reason else "O01 · 设备拒绝输出，已切换兼容模式",
            profileName = appliedRoute.title, levelDb = profile.levelDb,
            underruns = if (track != null && !offload) runCatching { track.underrunCount }.getOrNull() else null,
            product = routed?.productName?.toString().orEmpty(),
            pcmBitrate = pcmRate(encoding,hz,channels).orEmpty(),
            buffer = if (frames > 0 && hz > 0 && !offload && pcmDepth(encoding) != null) "$frames 帧 · ${frames*1000L/hz} ms" else "")
    }
}

internal fun rate(hz: Int): String? = when {
    hz <= 0 -> null
    hz % 1000 == 0 -> "${hz/1000} kHz"
    else -> "${hz/1000.0} kHz"
}

internal fun pcmDepth(encoding: Int): Int? = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 8
        AudioFormat.ENCODING_PCM_16BIT -> 16
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 32
        else -> null
}

internal fun pcmRate(encoding: Int, hz: Int, channels: Int): String? {
    if (hz <= 0 || channels <= 0) return null
    val bits = pcmDepth(encoding) ?: return null
    return "${bits.toLong() * hz * channels / 1000} kbps"
}

internal fun codecName(mime: String?): String? = when (mime) {
    "audio/mp4a-latm","audio/aac" -> "AAC"
    "audio/mpeg" -> "MP3"
    "audio/eac3-joc" -> "E-AC-3 JOC"
    "audio/eac3" -> "E-AC-3"
    "audio/ac3" -> "AC-3"
    "audio/ac4" -> "AC-4"
    "audio/true-hd" -> "TrueHD"
    "audio/raw" -> "PCM"
    "audio/x-flac" -> "FLAC"
    "audio/x-alac" -> "ALAC"
    "audio/x-unknown","audio/unknown" -> null
    else -> mime?.substringAfter('/')?.uppercase()
}

internal fun channelLabel(channels: Int) = when (channels) {
    1 -> "单声道"
    2 -> "立体声"
    in 3..32 -> "$channels 声道"
    else -> null
}

internal data class StreamSignal(val description: String, val hz: Int, val bitrate: String, val grade: AudioGrade?)

private fun Format.flacInfo() = initializationData.firstOrNull()?.takeIf {
    it.size >= 42 && it[0] == 0x66.toByte() && it[1] == 0x4c.toByte() && it[2] == 0x61.toByte() &&
        it[3] == 0x43.toByte() && it[4].toInt() and 127 == 0 && it[5].toInt() == 0 &&
        it[6].toInt() == 0 && it[7].toInt() == 34
}?.let { androidx.media3.extractor.FlacStreamMetadata(it,8) }

// Samsung's FLAC decoder can produce static when asked for float on a 16-bit stream.
// Request native precision before decoding. Never reinterpret the returned PCM bytes.
internal fun MediaCodecAdapter.Configuration.matchFlacPrecision() {
    if (codecInfo.name == "c2.sec.flac.decoder" && format.sampleMimeType == MimeTypes.AUDIO_FLAC &&
        mediaFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
        mediaFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT &&
        format.flacInfo()?.bitsPerSample == 16) {
        mediaFormat.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
    }
}

internal fun streamSignal(format: Format, bytes: Long, durationMs: Long): StreamSignal {
    val codec = codecName(format.sampleMimeType)
    val flac = if (codec == "FLAC") format.flacInfo() else null
    val rateHz = format.sampleRate.takeIf { it > 0 } ?: flac?.sampleRate ?: 0
    val channels = format.channelCount.takeIf { it > 0 } ?: flac?.channels ?: 0
    val depth = when (codec) {
        "PCM" -> pcmDepth(format.pcmEncoding)
        "FLAC" -> flac?.bitsPerSample?.takeIf { it in 4..32 }
        // ALACSpecificConfig is 24 bytes, with bitDepth at byte 5.
        "ALAC" -> format.initializationData.firstOrNull()?.takeIf { it.size == 24 }
            ?.get(5)?.toInt()?.takeIf { it in setOf(16,20,24,32) }
        else -> null
    }
    val grade = TrackSignal(codec.orEmpty(),depth = depth ?: 0,rate = rateHz,channels = channels,
        atmos = codec == "E-AC-3" && format.codecs.equals("ec+3",true)).grade
    val mean = averageBits(bytes,durationMs)
    val bitrate = when {
        format.averageBitrate >= 1000 -> "${format.averageBitrate / 1000} kbps"
        codec == "PCM" -> pcmRate(format.pcmEncoding,rateHz,channels)
        mean > 0 -> "约 ${mean / 1000} kbps"
        format.peakBitrate >= 1000 -> "峰值 ${format.peakBitrate / 1000} kbps"
        else -> null
    }
    val description = if (codec == "PCM") {
        outputDescription(format.pcmEncoding,rateHz,channels).ifBlank { "PCM" }
    } else listOfNotNull(codec,depth?.let { "$it bit" },
        rate(rateHz),channelLabel(channels)).joinToString(" · ")
    return StreamSignal(listOfNotNull(description.takeIf { it.isNotEmpty() },bitrate).joinToString(" · "),
        rateHz,bitrate.orEmpty(),grade)
}

internal fun streamDescription(format: Format?) = format?.let { streamSignal(it,0,0).description }.orEmpty()

private fun encodedName(encoding: Int) = when (encoding) {
    AudioFormat.ENCODING_E_AC3_JOC -> "E-AC-3 JOC"
    AudioFormat.ENCODING_E_AC3 -> "Dolby Digital Plus"
    AudioFormat.ENCODING_AC3 -> "Dolby Digital"
    AudioFormat.ENCODING_DOLBY_TRUEHD -> "Dolby TrueHD"
    AudioFormat.ENCODING_DOLBY_MAT -> "Dolby MAT"
    AudioFormat.ENCODING_AC4 -> "AC-4"
    else -> null
}

internal fun atmosPath(input: AudioGrade?, encoding: Int): String = when {
    encoding == AudioFormat.ENCODING_E_AC3_JOC -> "JOC 压缩音轨已交给 Android"
    input != AudioGrade.ATMOS -> ""
    encoding == AudioFormat.ENCODING_E_AC3 -> "以 E-AC-3 兼容格式输出"
    pcmDepth(encoding) != null -> "已解码为 PCM，无法确认全景声渲染"
    else -> ""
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
    val layout = channelLabel(channels)
    return listOfNotNull(pcm ?: encodedName(encoding),rate(hz),layout).joinToString(" · ")
}
