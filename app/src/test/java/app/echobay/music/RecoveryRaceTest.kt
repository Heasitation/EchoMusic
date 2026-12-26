package app.echobay.music

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecoveryRaceTest {
    @Test fun delayedTimeoutCannotReplaceNewOutputFailureInSameSession() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val model = MusicModel(app)
        val actual = ExoPlayer.Builder(app).build()
        val item = MediaItem.Builder().setMediaId("track").setMediaMetadata(
            MediaMetadata.Builder().setExtras(Bundle().apply { putString("session","race") }).build()
        ).build()
        var failure = PlaybackException("timeout",null,PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        model.player = object : ForwardingPlayer(actual) {
            override fun getCurrentMediaItem() = item
            override fun getPlayerError() = failure
        }
        try {
            model.onPlayerError(failure)
            assertNull(model.failure)
            failure = PlaybackException("output",null,PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
            model.onPlayerError(failure)
            val latest = model.failure
            assertTrue(latest.orEmpty().contains("音频输出失败"))
            model.expanded = false
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(2100,TimeUnit.MILLISECONDS)
            assertEquals(latest,model.failure)
            assertFalse(model.expanded)
        } finally {
            model.player = null
            actual.release()
        }
    }
}
