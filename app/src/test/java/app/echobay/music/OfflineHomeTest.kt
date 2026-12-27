package app.echobay.music

import android.os.Looper
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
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

    @Test fun failedRefreshKeepsRowsAndManualRetryBypassesCooldown() {
        val offline = java.util.concurrent.atomic.AtomicBoolean(true)
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (offline.get()) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody("""{"Items":[{"Id":"fresh","Name":"fresh","Type":"Audio"}],"TotalRecordCount":1}""")
                }
            }
            val page = model.page(Query(Kind.RECENT))
            compose.runOnIdle {
                model.api = Emby(Account(web.url("/music").toString(),"demo","u","test","device"))
                page.items = listOf(Entry("saved","saved","","",null,0,false,"","Audio",0))
                model.ensurePage(page)
            }
            await { !page.busy && page.error != null }
            org.junit.Assert.assertEquals("saved",page.items.single().id)
            org.junit.Assert.assertTrue(page.showingSaved)
            compose.runOnIdle {
                model.ensurePage(page)
                org.junit.Assert.assertFalse(page.busy)
                offline.set(false)
                compose.activity.lifecycleScope.launch { page.load(model,manual = true) }
            }
            await { !page.busy && page.items.singleOrNull()?.id == "fresh" }
            org.junit.Assert.assertFalse(page.showingSaved)
        }
    }

    @Test fun partialRefreshBoundsRequestsAndProtectsCompleteSnapshot() {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it,count) }
                    entered.countDown()
                    try {
                        release.await(12,TimeUnit.SECONDS)
                        if (request.requestUrl!!.encodedPath.startsWith("/1/")) return MockResponse().setResponseCode(503)
                        return MockResponse().setBody("""{"Items":[{"Id":"song","Name":"song","Type":"Audio"}],"TotalRecordCount":1}""")
                    } finally { active.decrementAndGet() }
                }
            }
            val page = model.page(Query(Kind.RECENT))
            val sources = (1..6).map { Emby(Account(web.url("/$it").toString(),"demo","u$it","test","device")) }
            try {
                compose.runOnIdle { model.api = combine(sources); model.ensurePage(page) }
                await { entered.count == 0L }
            } finally { release.countDown() }
            await { !page.busy }
            org.junit.Assert.assertEquals(4,peak.get())
            org.junit.Assert.assertEquals(5,page.items.size)
            org.junit.Assert.assertNotNull(page.notice)
            org.junit.Assert.assertFalse(page.canSaveHome)
        }
    }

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
