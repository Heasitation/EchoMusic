@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35], qualifiers = "zh-rCN-w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackScopeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tapAggregateThenHideAndRestorePlayingServiceFromLongPress() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val accounts = (1..4).map { Account("https://music.invalid","User $it","$it","test-$it","device") }
        val initial = Profiles(accounts).rename(accounts.first(),"家庭")
        // Supply only the encrypted store's result. The interaction still goes
        // through SourcePicker, its dialog, saveAggregate and profile switching.
        fun persisted(value: Profiles) = ReflectionHelpers.setField(app,"profiles",value)
        persisted(initial)
        app.store(initial,app.source(initial,SourceMode.SERVER))
        val model = MusicModel(app)
        var prepares = 0
        var stops = 0
        val player = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun stop() { stops++; super.stop() }
            override fun prepare() { prepares++ } // No media fetch in the UI test.
        }
        try {
            model.player = player
            val song = Entry("1","同名","歌手","",null,120000,false,"FLAC","Audio",1)
            model.play(listOf(song,song),1)
            model.current = player.currentMediaItem!!.entry()
            model.queue = QueueRows(player.currentTimeline)
            player.seekTo(23456L)
            // Media3 republishes equivalent Timeline instances asynchronously.
            // Check the ordered sessions as well as actual stop/prepare calls.
            fun sessions() = (0 until player.mediaItemCount).map {
                checkNotNull(player.getMediaItemAt(it).mediaMetadata.extras?.getString("session"))
            }
            val before = sessions()
            fun assertUninterrupted() {
                assertEquals(0,stops)
                assertEquals(1,prepares)
                assertEquals(before,sessions())
                assertEquals(1,player.currentMediaItemIndex)
                assertEquals(23456L,player.currentPosition)
            }
            compose.setContent { MaterialTheme(colorScheme = theme) { SourcePicker(model) {} } }
            val all = compose.onNodeWithText("聚合 · 全部来源")
            all.performClick()
            compose.runOnIdle {
                assertEquals(SourceMode.ALL,model.api!!.account.mode)
                assertUninterrupted()
                assertTrue(player.playWhenReady)
            }
            all.performTouchInput { longClick() }
            compose.onNodeWithText("家庭").assertIsOn().performClick()
            compose.onNodeWithText("已选 3/4 个服务").assertIsDisplayed()
            compose.runOnIdle { persisted(initial.withAggregate(accounts.drop(1).map { it.keyId }.toSet())) }
            compose.onNodeWithText("完成").performClick()
            compose.runOnIdle {
                assertNull(model.browsingCurrentId)
                assertEquals(accounts.first(),model.playbackApi!!.account)
                assertUninterrupted()
                assertTrue(player.playWhenReady)
                player.pause()
            }
            compose.onNodeWithText("聚合 · 已选来源").performTouchInput { longClick() }
            compose.onNodeWithText("家庭").assertIsOff().performClick()
            compose.runOnIdle { persisted(initial) }
            compose.onNodeWithText("完成").performClick()
            compose.runOnIdle {
                assertEquals(accounts,model.profiles.aggregate)
                assertEquals(model.playbackApi!!.scoped(song).id,model.browsingCurrentId)
                assertUninterrupted()
                assertFalse(player.playWhenReady)
            }
        } finally { player.release() }
    }

    @Test fun lateTimeoutCannotReplaceNewerFailureOrReopenDismissedPlayer() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val model = MusicModel(app)
        val phone = localSource(app)
        model.api = phone
        val song = Entry("42","测试","歌手","",null,120000,false,"FLAC","Audio",1)
        var problem: PlaybackException? = null
        val player = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun getPlayerError() = problem
        }
        try {
            model.player = player
            player.setMediaItem(phone.media(song,0))
            model.current = song
            model.lyricsCache.put("${phone.account.keyId}|42",Lyrics(emptyList(),"测试",true))
            compose.setContent { MaterialTheme(colorScheme = theme) { FullPlayer(model,song) } }
            val timeout = PlaybackException("timeout",null,PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
            val denied = PlaybackException("permission",null,PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
            compose.runOnIdle {
                problem = timeout
                model.onPlayerError(timeout)
                assertNull(model.failure)
                problem = denied
                model.onPlayerError(denied)
                assertTrue(model.expanded)
            }
            val message = compose.onNodeWithText(denied.playbackMessage(false))
            message.assertIsDisplayed()
            compose.runOnIdle { model.expanded = false }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(2100,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.runOnIdle {
                assertEquals(denied.playbackMessage(false),model.failure)
                assertFalse(model.expanded)
            }
        } finally { player.release() }
    }

    @Test fun morePanelKeepsThePlayingPhonesBadgeWhileBrowsingServer() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(audioPermission)
        val saved = Profiles(listOf(Account("https://music.invalid","demo","u","test","device")))
        ReflectionHelpers.setField(app,"profiles",saved)
        val phone = localSource(app)
        app.store(saved,phone)
        val model = MusicModel(app)
        val player = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun prepare() = Unit
        }
        try {
            model.player = player
            val song = Entry("42","本地曲目","歌手","",null,120000,false,"FLAC","Audio",1,
                signal = TrackSignal("FLAC"))
            phone.local!!.headers.remember(song.id,TrackSignal("FLAC",rate = 48000,depth = 24,channels = 2))
            model.play(listOf(song),0)
            model.current = player.currentMediaItem!!.entry()
            model.queue = QueueRows(player.currentTimeline)
            model.selectMode(SourceMode.SERVER)
            assertSame(phone,model.playbackApi)
            assertNull(model.browsingCurrentId)
            compose.setContent { MaterialTheme(colorScheme = theme) { FullPlayer(model,model.current!!) } }
            compose.onNodeWithContentDescription("更多").performClick()
            compose.onNodeWithText("播放队列").assertIsDisplayed()
            compose.onNodeWithText("Hi-Fi").assertIsDisplayed()
            compose.onNodeWithText("下载原曲").assertDoesNotExist()
        } finally { player.release() }
    }
}
