package app.echobay.music

import android.os.Looper
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CountDownLatch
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

    private class ResponseGate : Dispatcher() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val responded = CountDownLatch(1)

        override fun dispatch(request: RecordedRequest): MockResponse {
            entered.countDown()
            check(release.await(30,TimeUnit.SECONDS))
            return MockResponse().setResponseCode(401).also { responded.countDown() }
        }
    }

    private fun startCounts(): List<Job> {
        val scope = model.viewModelScope.coroutineContext.job
        val existing = scope.children.toSet()
        model.refreshCounts()
        return scope.children.filterNot { it in existing }.toList()
    }

    // Removing a profile clears counting immediately, even while its job is unwinding.
    private fun awaitCompletion(jobs: List<Job>) {
        val done = CountDownLatch(jobs.size)
        jobs.forEach { it.invokeOnCompletion { done.countDown() } }
        val start = System.nanoTime()
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done.await(10,TimeUnit.MILLISECONDS)) return
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15))
        fail("Count jobs still active")
    }

    @Test fun removedWhileQueuedMakesNoRequest() {
        MockWebServer().use { web ->
            val accounts = (1..3).map { Account(web.url("/").toString(),"a","$it","session$it","d") }
            val gate = ResponseGate()
            web.dispatcher = gate
            model.profiles = Profiles(accounts)
            val jobs = try {
                val started = startCounts()
                assertEquals(3,started.size)
                assertEquals(3,model.counting.size)
                model.profiles = Profiles(accounts.take(2))
                started
            } finally {
                gate.release.countDown()
            }
            awaitCompletion(jobs)
            assertTrue(model.counting.isEmpty())
            val owners = List(web.requestCount) { web.takeRequest().getHeader("X-Emby-Token") }.toSet()
            assertEquals(setOf("session1","session2"),owners)
        }
    }

    @Test fun removedAndReaddedAccountRejectsPriorResponse() {
        MockWebServer().use { web ->
            val account = Account(web.url("/").toString(),"a","a","test","d")
            val gate = ResponseGate()
            web.dispatcher = gate
            model.profiles = Profiles(listOf(account))
            val old = try {
                val job = startCounts().single()
                assertTrue("Old request never arrived",gate.entered.await(15,TimeUnit.SECONDS))
                assertTrue(job.isActive)
                model.remove(account,expired = true)
                assertTrue(model.profiles.saved.isEmpty())
                model.profiles = Profiles(listOf(account.copy()))
                model.resources[account.keyId] = ResourceCounts(42L,7L)
                job
            } finally {
                gate.release.countDown()
            }
            assertTrue("Old response not released",gate.responded.await(15,TimeUnit.SECONDS))
            awaitCompletion(listOf(old))
            assertTrue(old.isCancelled)
            assertTrue(model.counting.isEmpty())
            assertNull(model.countErrors[account.keyId])
            assertEquals(ResourceCounts(42L,7L),model.resources[account.keyId])
        }
    }
}
