package app.echobay.music

import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DownloadOwnerTest {
    @Test fun removedAccountCannotDownloadThroughLatePickerResult() = verifyOwner(false)
    @Test fun renewedSessionRejectsOldDownloadEvenWithSameSourceTag() = verifyOwner(true)

    @Test fun switchedAwayFromSavedAccountRejectsLateDownload() = verifyOwner(false,true)

    private fun verifyOwner(renewed: Boolean, keepOld: Boolean = false) {
        MockWebServer().use { web ->
            val model = MusicModel(ApplicationProvider.getApplicationContext<TideApp>())
            val old = Account(web.url("/").toString().trimEnd('/'),"test","a","obsolete","device")
            val live = old.copy(user = if (renewed) "a" else "b",token = "current")
            val row = Entry("song","One","Singer","Album",null,30000,false,"FLAC","Audio",1)
            val pending = DownloadSong(Emby(old),row)
            model.profiles = Profiles(if (keepOld) listOf(live,old) else listOf(live))
            val source = Emby(live)
            model.api = combine(listOf(source))
            web.enqueue(MockResponse().setResponseCode(403))
            model.downloads.start(pending)
            assertNull(web.takeRequest(400,TimeUnit.MILLISECONDS))
            assertFalse(model.downloads.status.containsKey(pending.key))
            model.downloads.start(DownloadSong(source,row))
            val request = web.takeRequest(3,TimeUnit.SECONDS)
            assertEquals("current",request?.getHeader("X-Emby-Token"))
            assertEquals(1,web.requestCount)
        }
    }
}
