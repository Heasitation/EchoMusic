package app.echobay.music

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class DiscoveryRotationTest {
    private fun songs(size: Int) = List(size) { n ->
        Entry("s${n % 3}:$n","Title $n","Artist ${n % 21}","Album ${n % 27}",null,90000,
            false,"FLAC","Audio",1,"s${n % 3}:${n % 27}")
    }

    @Test fun freshAcrossShelvesAndDaysAndBoundedForSmallLibraries() {
        val pool = songs(90)
        val day = LocalDate.of(2026,12,29)
        fun batch(date: LocalDate, prior: Discovery = Discovery()) = Ranker.rank(
            pool.take(50),pool.take(8),pool.take(20),emptyList(),pool,"owner:$date",prior.visibleIds(),true)
        val first = batch(day)
        assertEquals(first,batch(day))
        assertNotEquals(first,batch(day.plusDays(1)))
        val next = batch(day,first)
        assertEquals(28,next.visibleIds().size)
        assertTrue(first.visibleIds().intersect(next.visibleIds()).isEmpty())
        for (shelf in listOf(next.daily,next.picks)) {
            assertEquals(3,shelf.map { it.id.substringBefore(':') }.distinct().size)
            assertEquals(shelf.size,shelf.map { it.artist }.distinct().size)
        }
        for (n in 0..7) {
            val small = songs(n)
            val mix = Ranker.rank(small,emptyList(),emptyList(),emptyList(),small,"small",first.visibleIds(),true)
            assertEquals(n,mix.visibleIds().size)
            for (shelf in listOf(mix.daily,mix.picks)) assertEquals(shelf.size,shelf.distinctBy { it.id }.size)
        }
    }

    @Test fun scarceCandidatesAreNotRepeatedAcrossHomeShelves() {
        for (n in listOf(6,1,0,2,3,7,16,24,27,28,29)) {
            val rows = songs(n)
            for (aggregate in listOf(false,true)) {
                val mix = Ranker.rank(rows,emptyList(),rows,emptyList(),rows,"small",
                    rows.mapTo(linkedSetOf()) { it.id },aggregate)
                assertEquals(minOf(28,n),mix.visibleIds().size)
                assertEquals("pool=$n",mix.visibleIds().size,mix.daily.size + mix.picks.size)
                // An empty daily shelf triggers the home page's recent-track fallback.
                assertEquals(n == 0,mix.daily.isEmpty())
            }
        }
    }

    @Test fun returningToHomeReranksWithoutRefetchingAndRejectsAnOldOwnersPool() {
        val model = MusicModel(ApplicationProvider.getApplicationContext<TideApp>())
        val main = shadowOf(Looper.getMainLooper())
        fun awaitBatch(old: Discovery) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (model.discovery === old) {
                check(System.nanoTime() < deadline)
                main.idleFor(10,TimeUnit.MILLISECONDS)
                Thread.yield()
            }
        }
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody("""{"Items":[]}""")
            }
            val account = Account(web.url("/audio").toString(),"test","one","","phone")
            val server = Emby(account)
            model.api = server
            val rows = songs(60)
            model.page(Query(Kind.RECENT)).items = rows
            val empty = model.discovery
            model.discover(rows)
            awaitBatch(empty)
            val first = model.discovery
            val calls = web.requestCount
            assertTrue(calls > 0)
            model.revisitHome()
            awaitBatch(first)
            val second = model.discovery
            assertTrue(first.visibleIds().intersect(second.visibleIds()).isEmpty())
            assertEquals(calls,web.requestCount)
            model.discover(rows,manual = true)
            awaitBatch(second)
            assertTrue(web.requestCount > calls)
            model.api = Emby(account.copy(user = "two"))
            model.discovery = Discovery()
            model.revisitHome()
            main.idle()
            assertTrue(model.discovery.visibleIds().isEmpty())
        }
    }
}
