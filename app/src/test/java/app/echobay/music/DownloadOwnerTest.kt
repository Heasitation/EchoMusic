package app.echobay.music

import android.net.Uri
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DownloadOwnerTest {
    private val app = ApplicationProvider.getApplicationContext<TideApp>()
    private val model = MusicModel(app)
    private val row = Entry("song","One","Singer","Album",null,30000,false,"FLAC","Audio",1)

    private class Gate(slots: Int) : Dispatcher() {
        val entered = CountDownLatch(slots)
        val release = CountDownLatch(1)
        override fun dispatch(request: RecordedRequest): MockResponse {
            entered.countDown()
            check(release.await(30,TimeUnit.SECONDS))
            return MockResponse().setResponseCode(403)
        }
    }

    // The main looper stays paused while we capture jobs, including jobs waiting for a slot.
    private fun start(song: DownloadSong, chosen: Uri? = null): Job? {
        val root = model.viewModelScope.coroutineContext.job
        val before = root.children.toSet()
        model.downloads.start(song,chosen)
        val started = root.children.filterNot { it in before }.toList()
        assertTrue(started.size <= 1)
        return started.firstOrNull()
    }

    private fun finish(vararg jobs: Job) {
        val done = CountDownLatch(jobs.size)
        jobs.forEach { it.invokeOnCompletion { done.countDown() } }
        val start = System.nanoTime()
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done.await(10,TimeUnit.MILLISECONDS)) return
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15))
        fail("Download tasks did not finish")
    }

    @Test fun removedAccountCannotDownloadThroughLatePickerResult() = verifyOwner(false)
    @Test fun renewedSessionRejectsOldDownloadEvenWithSameSourceTag() = verifyOwner(true)
    @Test fun switchedAwayFromSavedAccountRejectsLateDownload() = verifyOwner(false,true)

    private fun verifyOwner(renewed: Boolean, keepOld: Boolean = false) {
        MockWebServer().use { web ->
            val old = Account(web.url("/").toString().trimEnd('/'),"test","a","obsolete","device")
            val live = old.copy(user = if (renewed) "a" else "b",token = "current")
            val pending = DownloadSong(Emby(old),row)
            model.profiles = Profiles(if (keepOld) listOf(live,old) else listOf(live))
            val source = Emby(live)
            model.api = combine(listOf(source))
            val gate = Gate(1)
            web.dispatcher = gate
            val current = try {
                assertNull(start(pending))
                assertFalse(model.downloads.status.containsKey(pending.key))
                val job = checkNotNull(start(DownloadSong(source,row)))
                assertTrue(gate.entered.await(15,TimeUnit.SECONDS))
                job
            } finally { gate.release.countDown() }
            finish(current)
            assertTrue(model.downloads.status.isEmpty())
            assertEquals(1,web.requestCount)
            assertTrue(web.takeRequest().getHeader("X-Emby-Token") == live.token)
        }
    }

    @Test fun queuedDownloadCannotContactRemovedLine() {
        MockWebServer().use { web ->
            val base = web.url("/default").toString()
            val line = web.url("/old").toString()
            val old = Account(base,"test","a","test","device",ServerLines("same",listOf(ServerLine(line,"backup")),line))
            val source = Emby(old)
            model.profiles = Profiles(listOf(old))
            model.api = source
            val gate = Gate(2)
            web.dispatcher = gate
            val tasks = try {
                val jobs = (1..3).map { checkNotNull(start(DownloadSong(source,row.copy(id = "song$it")))) }
                assertTrue(gate.entered.await(15,TimeUnit.SECONDS))
                assertEquals(2,web.requestCount)
                // saveLines updates the existing provider in place, after the call was created.
                source.applyLines(ServerLines())
                model.profiles = model.profiles.replaceLines(old,source.account.lines)
                jobs
            } finally { gate.release.countDown() }
            finish(*tasks.toTypedArray())
            assertTrue(model.downloads.status.isEmpty())
            assertEquals(2,web.requestCount)
            repeat(2) { assertTrue(web.takeRequest().path!!.startsWith("/old/")) }
            finish(checkNotNull(start(DownloadSong(source,row.copy(id = "song3")))))
            assertEquals(3,web.requestCount)
            assertEquals("/default/emby/Items/song3/Download",web.takeRequest().path)
        }
    }

    @Test fun searchCanDownloadFromAnotherSavedSourceOnlyInOriginalContext() {
        MockWebServer().use { web ->
            val active = Emby(Account(web.url("/a").toString(),"a","a","first","device"))
            val other = Emby(active.account.copy(base = web.url("/b").toString(),token = "second"))
            model.profiles = Profiles(listOf(active.account,other.account))
            model.api = active
            val selected = DownloadSong(other,row,searchContext = active)
            web.enqueue(MockResponse().setResponseCode(403))
            finish(checkNotNull(start(selected)))
            assertEquals(1,web.requestCount)
            val request = web.takeRequest()
            assertEquals("/b/emby/Items/song/Download",request.path)
            assertTrue(request.getHeader("X-Emby-Token") == other.account.token)
            model.api = other
            assertNull(start(selected))
            model.api = active
            model.profiles = model.profiles.without(other.account)
            assertNull(start(selected))
            assertEquals(1,web.requestCount)
        }
    }
}
