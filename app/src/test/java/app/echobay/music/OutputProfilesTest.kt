@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.media.AudioDeviceInfo
import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OutputProfilesTest {
    @Test fun migratesGlobalEngineAndKeepsPerDriverBuffers() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("profiles-test",0)
        prefs.edit().putString(Engine.KEY,"OPENSL").apply()
        val store = OutputProfiles(prefs)
        val route = OutputRoute.USB
        assertEquals(Engine.OPENSL,store.resolve(route).engine)
        val usb = OutputProfile(Engine.TRACK,500,96000,-3)
        store.save(route,usb)
        store.save(OutputRoute.GENERAL,OutputProfile(Engine.AAUDIO,120,0,-6))
        assertEquals(usb,OutputProfiles(prefs).resolve(route))
        assertEquals(-6,store.resolve(OutputRoute.WIRED).levelDb)
        store.save(route,OutputProfile(Engine.OPENSL,60,0,-3))
        assertEquals(usb,store.read(route,Engine.TRACK))
        assertEquals(0,store.resolve(route).rateHz)
        assertEquals(60,store.resolve(route).bufferMs)
        store.reset(route)
        assertEquals(store.resolve(OutputRoute.GENERAL),store.resolve(route))
        assertEquals(0,store.read(route,Engine.TRACK).bufferMs)
        store.reset(OutputRoute.GENERAL)
        assertEquals(OutputProfile(),store.resolve(route))
    }

    @Test fun limitsBufferToWholeFramesAndSystemMinimum() {
        val provider = PcmBufferSize { OutputProfile(bufferMs = 120) }
        fun size(min: Int) = provider.getBufferSizeInBytes(min,C.ENCODING_PCM_16BIT,
            DefaultAudioSink.OUTPUT_MODE_PCM,4,44100,-1,1.0)
        assertEquals(5292*4,size(100))
        assertEquals(24004,size(24001))
        assertEquals(2880,OutputProfile(Engine.PCM,60).nativeFrames(48000))
        assertEquals(9600,OutputProfile(Engine.OPENSL).nativeFrames(48000))
        val base = OutputProfile()
        assertFalse(base.needsRestart(base.copy(levelDb = -6)))
        assertTrue(base.needsRestart(base.copy(rateHz = 48000)))
        assertEquals(0.5012f,base.copy(levelDb = -6).gain,.001f)
    }

    @Test fun failedCustomOutputDoesNotLoopOrLoseSettings() {
        val output = AudioOutput()
        val wanted = OutputProfile(Engine.TRACK,120,96000,-6)
        output.profile = output.select(OutputRoute.USB,wanted)
        assertTrue(output.recover())
        assertEquals(OutputProfile(levelDb = -6),output.profile)
        assertFalse(output.recover())
        assertEquals(output.profile,output.select(OutputRoute.USB,wanted))
        assertEquals(OutputProfile(levelDb = -3),output.select(OutputRoute.USB,wanted.copy(levelDb = -3)))
        val adjusted = wanted.copy(rateHz = 48000)
        output.profile = output.select(OutputRoute.USB,adjusted)
        assertEquals(adjusted,output.profile)
        assertTrue(output.recover())
        assertEquals(adjusted,output.select(OutputRoute.BLUETOOTH,adjusted))
    }

    @Test fun customEngineWithAutomaticBufferCanRecoverOnce() {
        for (engine in Engine.entries.filter { it != Engine.TRACK }) {
            val output = AudioOutput()
            val requested = OutputProfile(engine = engine, levelDb = -6)
            output.profile = output.select(OutputRoute.USB, requested)
            assertTrue(engine.name, output.recover())
            assertEquals(OutputProfile(levelDb = -6), output.profile)
            assertFalse(output.recover())
            assertEquals(output.profile, output.select(OutputRoute.USB, requested))
            assertEquals(requested, output.select(OutputRoute.WIRED, requested))
        }
        val normal = AudioOutput()
        assertFalse(normal.recover())
    }

    @Test fun offloadIsOptionalAndRequiresGaplessSupportForGaplessAudio() {
        val direct = Engine.DIRECT.offloadPreferences()
        assertEquals(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED, direct.audioOffloadMode)
        assertTrue(direct.isGaplessSupportRequired)
        for (engine in Engine.entries.filter { it != Engine.DIRECT }) {
            assertEquals(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
                engine.offloadPreferences().audioOffloadMode)
        }
    }

    @Test fun mapsActiveAndroidDeviceTypes() {
        assertEquals(OutputRoute.WIRED,OutputRoute.from(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(OutputRoute.SPEAKER,OutputRoute.from(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(OutputRoute.BLUETOOTH,OutputRoute.from(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertEquals(OutputRoute.BLUETOOTH,OutputRoute.from(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals(OutputRoute.USB,OutputRoute.from(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(OutputRoute.HDMI,OutputRoute.from(AudioDeviceInfo.TYPE_HDMI_EARC))
        assertEquals(OutputRoute.GENERAL,OutputRoute.from(AudioDeviceInfo.TYPE_UNKNOWN))
    }
}
