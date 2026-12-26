package app.echobay.music

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineHomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val model by lazy { MusicModel(ApplicationProvider.getApplicationContext<TideApp>()) }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5000) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun songsAppearBeforeSlowAlbums() = delayedHome(false)
    @Test fun switchingLineDuringRefreshDiscardsOldSongsAndReloads() = delayedHome(true)

    private fun delayedHome(switch: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val old = url.encodedPath.startsWith("/old/")
                    val album = url.queryParameter("IncludeItemTypes") == "MusicAlbum"
                    if (old && album != switch) {
                        entered.countDown()
                        release.await(12,TimeUnit.SECONDS)
                    }
                    val id = if (old) "old" else "new"
                    return MockResponse().setBody(if (album) """{"Items":[],"TotalRecordCount":0}"""
                        else """{"Items":[{"Id":"$id","Name":"$id","Type":"Audio"}],"TotalRecordCount":1}""")
                }
            }
            val api = Emby(Account(web.url("/old").toString(),"demo","u","test","device"))
            val page = model.page(Query(Kind.RECENT))
            try {
                compose.runOnIdle { model.api = api; model.ensurePage(page) }
                await { entered.count == 0L }
                if (switch) {
                    val line = web.url("/new").toString()
                    compose.runOnIdle {
                        api.applyLines(ServerLines(selected = line,extra = listOf(ServerLine(line,"two"))))
                        model.revision++
                        model.ensurePage(page)
                    }
                    release.countDown()
                    await { !page.busy && page.items.singleOrNull()?.id == "new" }
                } else await { page.items.singleOrNull()?.id == "old" }
            } finally { release.countDown() }
            await { !page.busy }
        }
    }
}
