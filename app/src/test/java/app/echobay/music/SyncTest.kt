package app.echobay.music

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private val item = Entry("7","夏日回声","潮汐乐队","夏天",null,210000,false,"FLAC","Audio",1,"a")

    @Test fun invalidatedBatchKeepsOfflineEditsForSameOwnerOnly() = runBlocking {
        MockWebServer().use { web ->
            val account = Account(web.url("/").toString(),"a","a","old","d")
            val old = Emby(account)
            val fresh = Emby(account.copy(token = "new"))
            val other = Emby(account.copy(user = "b",token = "other"))
            val prefs = app.getSharedPreferences("batch-session",0)
            val queue = FavoriteSync(prefs)
            queue.put(old,item,true)
            queue.put(old,item.copy(id = "8"),true)
            repeat(3) { web.enqueue(MockResponse().setResponseCode(204)) }
            var live = account
            val pass = async(start = CoroutineStart.UNDISPATCHED) {
                queue.flush(listOf(old)) { it == live }
            }
            assertEquals("old",web.takeRequest(3,java.util.concurrent.TimeUnit.SECONDS)?.getHeader("X-Emby-Token"))
            live = fresh.account
            assertEquals(0,pass.await())
            assertEquals(1,web.requestCount)
            val restored = FavoriteSync(prefs)
            assertEquals(0,restored.flush(listOf(other)))
            assertEquals(2,restored.flush(listOf(fresh)))
            assertEquals(0,restored.pending(fresh))
            assertEquals(3,web.requestCount)
            repeat(2) {
                assertEquals("new",web.takeRequest().getHeader("X-Emby-Token"))
            }
            restored.put(other,item,true)
            restored.drop(fresh)
            assertEquals(1,restored.pending(other))
            assertNull(restored.value(fresh,item))
        }
    }
    @Test fun renewedLoginDuringUploadDelayUsesOnlyCurrentCredentials() {
        MockWebServer().use { web ->
            val old = Account(web.url("/").toString(),"a","a","obsolete","d")
            val fresh = old.copy(token = "renewed")
            val model = MusicModel(app)
            val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            model.profiles = Profiles(listOf(old))
            model.favorites.put(Emby(old),item,true)
            model.syncFavorites()
            main.idleFor(300,java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(0,web.requestCount)
            model.profiles = Profiles(listOf(fresh))
            model.syncFavorites()
            web.enqueue(MockResponse().setResponseCode(204))
            main.idleFor(400,java.util.concurrent.TimeUnit.MILLISECONDS)
            val request = web.takeRequest(3,java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("renewed",request?.getHeader("X-Emby-Token"))
        }
    }

    @Test fun offlineFavoriteSurvivesRestartAndUploadsToCorrectSource() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val first = Emby(Account(web.url("/").toString(),"a","a","first-token","d"))
            val second = Emby(first.account.copy(name = "b",user = "b",token = "second-token"))
            val all = combine(listOf(first,second))
            val prefs = app.getSharedPreferences("test-outbox",0)
            val outbox = FavoriteSync(prefs)
            val hit = second.scoped(item)
            outbox.put(all,hit,true)
            assertEquals(0,web.requestCount)
            assertEquals(listOf(hit.copy(favorite = true)),outbox.overlay(all,Kind.FAVORITES,emptyList()))
            assertTrue(outbox.overlay(first,Kind.FAVORITES,emptyList()).isEmpty())
            assertEquals(true,outbox.value(second,item))
            web.enqueue(MockResponse().setResponseCode(503))
            assertEquals(0,outbox.flush(listOf(first,second)))
            assertEquals("HTTP 503",outbox.lastError(second))
            assertNull(outbox.lastError(first))
            val restored = FavoriteSync(prefs)
            assertEquals(1,restored.pending(second))
            assertFalse(prefs.all.toString().contains("second-token"))
            web.enqueue(MockResponse().setResponseCode(204))
            assertEquals(1,restored.flush(listOf(first,second)))
            assertEquals(0,restored.pending(all))
            assertNull(restored.lastError(all))
            repeat(2) {
                val request = web.takeRequest()
                assertEquals("POST",request.method)
                assertEquals("/emby/Users/b/FavoriteItems/7",request.path)
                assertEquals("second-token",request.getHeader("X-Emby-Token"))
            }
        }
    }

    @Test fun finalToggleWinsAndPlaylistIsSeparate() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            val api = Emby(Account(web.url("/").toString(),"a","a","test","d"))
            val changes = FavoriteSync(app.getSharedPreferences("test-playlist",0))
            val playlist = item.copy(type = "Playlist")
            changes.put(api,playlist,true)
            assertTrue(changes.overlay(api,Kind.FAVORITES,emptyList()).isEmpty())
            assertEquals(1,changes.overlay(api,Kind.SAVED_PLAYLISTS,emptyList()).size)
            changes.put(api,playlist,false)
            assertTrue(changes.overlay(api,Kind.SAVED_PLAYLISTS,listOf(playlist)).isEmpty())
            web.enqueue(MockResponse().setResponseCode(204))
            assertEquals(1,changes.flush(listOf(api)))
            assertEquals("DELETE",web.takeRequest().method)
            assertEquals(1,web.requestCount)
            changes.put(api,item,true)
            changes.drop(api)
            assertEquals(0,changes.pending(api))
        }
    }

    @Test fun localOnlyHasNoUpload() {
        val phone = localSource(app)
        val changes = FavoriteSync(app.getSharedPreferences("test-phone",0))
        changes.put(phone,item,true)
        assertEquals(0,changes.pending(phone))
        assertEquals(true,changes.value(phone,item))
        assertTrue(app.prefs.getStringSet("phone.favorites",emptySet())!!.contains("7"))
    }
}
