package app.echobay.music

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SourceBadgeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun recycledRowsKeepProbedGradeWithoutBorrowingAnotherSourcesHeader() {
        val local = localSource(ApplicationProvider.getApplicationContext<TideApp>())
        val library = checkNotNull(local.local)
        val remote = Emby(Account("https://service.invalid","service","a","","device"))
        val owner = combine(listOf(local,remote))
        val track = Entry("42","Shared","Artist","",null,120000,false,"FLAC","Audio",1,
            signal = TrackSignal("FLAC"))
        val phoneRow = local.scoped(track)
        val selected = mutableStateOf<Entry?>(phoneRow)
        compose.mainClock.autoAdvance = false
        compose.setContent { selected.value?.let { SongRow(it,false,{},owner = owner) {} } }
        fun advance() {
            // Dispatch the write before advancing the paused test clock. Otherwise
            // row disposal and recreation can arrive in the same frame.
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
        }
        advance()
        compose.onNodeWithText("无损").assertDoesNotExist()
        val headers = library.headers
        headers.remember("42",TrackSignal("FLAC",rate = 48000,depth = 24,channels = 2))
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText("Hi-Fi").assertIsDisplayed()
        repeat(3) {
            selected.value = null
            advance()
            compose.onNodeWithText("Hi-Fi").assertDoesNotExist()
            selected.value = phoneRow
            advance()
            compose.onNodeWithText("Hi-Fi").assertIsDisplayed()
            compose.onNodeWithText("无损").assertDoesNotExist()
        }
        selected.value = remote.scoped(track.copy(signal = TrackSignal("AAC",rate = 96000,depth = 24)))
        advance()
        AudioGrade.entries.forEach { compose.onNodeWithText(it.badge).assertDoesNotExist() }
        selected.value = phoneRow
        advance()
        compose.onNodeWithText("Hi-Fi").assertIsDisplayed()
        library.invalidate()
        headers.remember("42",TrackSignal("FLAC",rate = 96000,depth = 24))
        advance()
        assertNull(library.headers["42"])
        AudioGrade.entries.forEach { compose.onNodeWithText(it.badge).assertDoesNotExist() }
    }
}
