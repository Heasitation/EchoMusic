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

internal data class OutputInfo(val stream: String = "", val output: String = "", val device: String = "")

internal class AudioOutput {
    @Volatile private var observed = WeakReference<AudioTrack>(null)
    private var source = WeakReference<ExoPlayer>(null)

    // Use Media3's normal track creation, retaining no ownership of the AudioTrack.
    fun renderers(context: Context) = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider { config, attributes, id ->
                    DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id)
                        .also { observed = WeakReference(it) }
                }.build()
    }

    fun attach(player: ExoPlayer?) {
        observed.clear()
        source = WeakReference(player)
    }

    fun snapshot(): OutputInfo {
        val player = source.get() ?: return OutputInfo()
        if (player.currentMediaItem == null) return OutputInfo()
        val stream = streamDescription(player.audioFormat)
        val track = observed.get()?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
            ?: return OutputInfo(stream)
        val output = runCatching { outputDescription(track.audioFormat, track.sampleRate, track.channelCount) }.getOrDefault("")
        val route = runCatching { track.routedDevice?.type }.getOrNull()
        val device = when (route) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "扬声器"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> "蓝牙"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频"
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
            else -> ""
        }
        return OutputInfo(stream, output, device)
    }
}

private fun rate(hz: Int): String? = when {
    hz <= 0 -> null
    hz % 1000 == 0 -> "${hz/1000} kHz"
    else -> "${hz/1000.0} kHz"
}

internal fun streamDescription(format: Format?): String {
    if (format == null) return ""
    val codec = when (val mime = format.sampleMimeType) {
        "audio/mp4a-latm" -> "AAC"
        "audio/mpeg" -> "MP3"
        "audio/raw" -> "PCM"
        else -> mime?.substringAfter('/')?.uppercase()
    }
    val bitrate = format.averageBitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" }
    return listOfNotNull(codec, rate(format.sampleRate), bitrate).joinToString(" · ")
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
