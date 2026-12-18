@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlin.math.ceil
import kotlin.math.pow

internal enum class OutputRoute(val title: String) {
    GENERAL("通用"), SPEAKER("扬声器"), WIRED("有线耳机"), BLUETOOTH("蓝牙"), USB("USB DAC"), HDMI("HDMI");

    companion object {
        fun from(type: Int): OutputRoute = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> SPEAKER
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG -> WIRED
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> BLUETOOTH
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> USB
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> HDMI
            else -> GENERAL
        }
    }
}

internal val trackRates = listOf(0,44100,48000,96000)
internal val levelsDb = listOf(0,-3,-6,-9,-12)
internal fun Engine.buffers() = when {
    native -> listOf(0,60,120,200)
    this == Engine.TRACK -> listOf(0,60,120,200,500)
    else -> listOf(0)
}

internal data class OutputProfile(val engine: Engine = Engine.TRACK, val bufferMs: Int = 0,
                                  val rateHz: Int = 0, val levelDb: Int = 0) {
    val gain get() = 10.0.pow(levelDb / 20.0).toFloat()
    fun nativeFrames(hz: Int) = hz * (bufferMs.takeIf { it in 1..200 } ?: 200) / 1000
    fun needsRestart(next: OutputProfile) = engine != next.engine || rateHz != next.rateHz || bufferMs != next.bufferMs
}

// No device identifiers or Bluetooth permissions. Absence of a route's engine
// means it inherits the general profile, including later edits.
internal class OutputProfiles(private val prefs: SharedPreferences) {
    private fun OutputRoute.prefix() = if (this == OutputRoute.GENERAL) "output." else "output.$name."
    fun independent(route: OutputRoute) = route == OutputRoute.GENERAL || prefs.contains(route.prefix()+"engine")
    fun resolve(route: OutputRoute): OutputProfile = read(if (independent(route)) route else OutputRoute.GENERAL)

    fun read(route: OutputRoute, forEngine: Engine? = null): OutputProfile {
        val prefix = route.prefix()
        val name = prefs.getString(prefix+"engine",null)
        val engine = forEngine ?: Engine.entries.firstOrNull { it.name == name } ?: Engine.TRACK
        val ms = prefs.getInt(prefix+engine.name+".buffer",0)
        val hz = prefs.getInt(prefix+"rate",0)
        val db = prefs.getInt(prefix+"level",0)
        return OutputProfile(engine,ms.takeIf { it in engine.buffers() } ?: 0,
            hz.takeIf { engine == Engine.TRACK && it in trackRates } ?: 0,db.takeIf { it in levelsDb } ?: 0)
    }

    fun save(route: OutputRoute, value: OutputProfile) {
        val prefix = route.prefix()
        val edit = prefs.edit().putString(prefix+"engine",value.engine.name)
            .putInt(prefix+value.engine.name+".buffer",value.bufferMs)
            .putInt(prefix+"level",value.levelDb)
        if (value.engine == Engine.TRACK) edit.putInt(prefix+"rate",value.rateHz)
        edit.apply()
    }

    fun reset(route: OutputRoute) {
        val prefix = route.prefix()
        val edit = prefs.edit().remove(prefix+"engine").remove(prefix+"level").remove(prefix+"rate")
        Engine.entries.forEach { edit.remove(prefix+it.name+".buffer") }
        edit.apply()
    }
}

internal class PcmBufferSize(private val current: () -> OutputProfile) : DefaultAudioSink.AudioTrackBufferSizeProvider {
    override fun getBufferSizeInBytes(min: Int, encoding: Int, mode: Int, frame: Int,
                                      hz: Int, bitrate: Int, speed: Double): Int {
        val ms = current().bufferMs
        if (ms == 0 || mode != DefaultAudioSink.OUTPUT_MODE_PCM || frame <= 0 || hz <= 0)
            return DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
                .getBufferSizeInBytes(min,encoding,mode,frame,hz,bitrate,speed)
        val frames = ceil(hz * ms.toDouble() * speed.coerceAtLeast(1.0) / 1000).toInt()
        return maxOf(frames,(min+frame-1)/frame) * frame
    }
}

// Media3 converts integer PCM to 16-bit before this processor. Fixed rates
// resample PCM only. An unchanged rate leaves the processor inactive.
internal class OutputRate(private val sonic: SonicAudioProcessor = SonicAudioProcessor(),
                          private val current: () -> OutputProfile) : AudioProcessor by sonic {
    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val hz = current().rateHz
        sonic.setOutputSampleRateHz(if (hz > 0) hz else SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE)
        return sonic.configure(inputAudioFormat)
    }
}
