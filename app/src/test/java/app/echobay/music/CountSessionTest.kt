package app.echobay.music

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CountSessionTest {
    private val model = MusicModel(ApplicationProvider.getApplicationContext<TideApp>())
    private fun drain() {
        repeat(300) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (model.counting.isEmpty()) return
            Thread.sleep(10)
        }
        fail("Counts still active")
    }

    @Test fun removedWhileQueuedMakesNoRequest() {
        MockWebServer().use { web ->
            val accounts = (1..3).map { Account(web.url("/").toString(),"a","$it","session$it","d") }
            repeat(12) { web.enqueue(MockResponse().setResponseCode(401)) }
            model.profiles = Profiles(accounts)
            model.refreshCounts()
            assertEquals(3,model.counting.size)
            model.profiles = Profiles(accounts.take(2))
            drain()
            val owners = List(web.requestCount) { web.takeRequest().getHeader("X-Emby-Token") }.toSet()
            assertEquals(setOf("session1","session2"),owners)
        }
    }

    @Test fun removedAndReaddedAccountRejectsPriorResponse() {
        MockWebServer().use { web ->
            val account = Account(web.url("/").toString(),"a","a","test","d")
            web.enqueue(MockResponse().setResponseCode(401))
            model.profiles = Profiles(listOf(account))
            model.refreshCounts()
            assertNotNull(web.takeRequest(3,TimeUnit.SECONDS))
            model.remove(account,expired = true)
            assertTrue(model.profiles.saved.isEmpty())
            model.profiles = Profiles(listOf(account.copy()))
            model.resources[account.keyId] = ResourceCounts(42L,7L)
            drain()
            assertNull(model.countErrors[account.keyId])
            assertEquals(42L,model.resources[account.keyId]?.songs)
        }
    }
}
