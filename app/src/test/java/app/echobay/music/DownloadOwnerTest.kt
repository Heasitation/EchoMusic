package app.echobay.music

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore.Audio.Media
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DownloadOwnerTest {
    private val app = ApplicationProvider.getApplicationContext<TideApp>()
    private val store = ViewModelStore()
    private val model = ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[MusicModel::class.java]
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

    private fun start(song: DownloadSong) = model.downloads.start(song)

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

    @Test fun removedAccountCannotDownloadThroughLateAction() = verifyOwner(false)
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

    @Test fun clearingModelClosesBlockedCallBeforeServerResponds() = interruptDownload(clear = true)
    @Test fun explicitCancelFinishesBeforeRetryWithRenewedSession() = interruptDownload(clear = false)

    private fun interruptDownload(clear: Boolean) {
        MockWebServer().use { web ->
            val old = Account(web.url("/").toString().trimEnd('/'),"test","a","obsolete","device")
            model.profiles = Profiles(listOf(old))
            val source = Emby(old)
            model.api = source
            val song = DownloadSong(source,row)
            val gate = Gate(1)
            web.dispatcher = gate
            try {
                val active = checkNotNull(start(song))
                assertTrue(gate.entered.await(15,TimeUnit.SECONDS))
                assertNull(start(song))
                if (clear) store.clear() else model.downloads.cancel(song.key)
                finish(active)
                assertTrue(active.isCancelled)
                assertTrue(model.downloads.status.isEmpty())
            } finally { gate.release.countDown() }
            assertEquals(1,web.requestCount)
            assertTrue(web.takeRequest().getHeader("X-Emby-Token") == old.token)
            if (!clear) {
                val live = old.copy(token = "current")
                model.profiles = Profiles(listOf(live))
                val current = Emby(live)
                model.api = current
                finish(checkNotNull(start(DownloadSong(current,row))))
                assertEquals(2,web.requestCount)
                assertTrue(web.takeRequest().getHeader("X-Emby-Token") == live.token)
                assertTrue(model.downloads.status.isEmpty())
            }
        }
    }

    @Test fun revokeDuringCloseDiscardsOnlyTheOldPendingRow() {
        MockWebServer().use { web ->
            val old = Account(web.url("/").toString().trimEnd('/'),"test","a","old","device")
            val source = Emby(old)
            model.profiles = Profiles(listOf(old))
            model.api = source
            val resolver = Shadows.shadowOf(app.contentResolver)
            resolver.setNextDatabaseIdForInserts(200)
            val uri = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI,201)
            val closing = CountDownLatch(1)
            val release = CountDownLatch(1)
            resolver.registerOutputStream(uri,object : java.io.ByteArrayOutputStream() {
                override fun close() {
                    closing.countDown()
                    check(release.await(30,TimeUnit.SECONDS))
                }
            })
            web.enqueue(MockResponse().setBody("fLaCdata"))
            val job = try {
                val active = checkNotNull(start(DownloadSong(source,row)))
                assertTrue(closing.await(15,TimeUnit.SECONDS))
                model.downloads.removeSource(source.tag)
                val renewed = old.copy(token = "new")
                model.profiles = Profiles(listOf(renewed))
                model.api = Emby(renewed)
                active
            } finally { release.countDown() }
            finish(job)
            assertTrue(job.isCancelled)
            assertEquals(listOf(uri),resolver.deleteStatements.map { it.uri })
            assertTrue(resolver.updateStatements.isEmpty())
            assertTrue(model.downloads.status.isEmpty())
            web.enqueue(MockResponse().setResponseCode(403))
            val current = checkNotNull(model.api)
            finish(checkNotNull(start(DownloadSong(current,row))))
            assertEquals(2,web.requestCount)
            assertTrue(web.takeRequest().getHeader("X-Emby-Token") == old.token)
            assertTrue(web.takeRequest().getHeader("X-Emby-Token") == current.account.token)
        }
    }

    @Test @Config(sdk = [30,35])
    fun lostPublishReplyDoesNotDeleteCompleteSong() = publishBeforeReply(cancel = false)

    @Test @Config(sdk = [30,35])
    fun cancellationAfterPublishStillInvalidatesPhoneLibrary() = publishBeforeReply(cancel = true)

    @Test @Config(sdk = [30,35])
    fun failedPublicationStillRemovesUnfinishedSong() = publishBeforeReply(cancel = false,commit = false)

    private fun publishBeforeReply(cancel: Boolean, commit: Boolean = true) {
        val target = audioUri("501")
        val output = java.io.ByteArrayOutputStream()
        val publishing = CountDownLatch(1)
        val reply = CountDownLatch(1)
        var visible = false
        var deleted = false
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        Shadows.shadowOf(app.contentResolver).registerOutputStream(target,output)
        ShadowContentResolver.registerProviderInternal("media",object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                assertEquals(1,values!!.getAsInteger(Media.IS_PENDING).toInt())
                return target
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
                assertEquals(target,uri)
                assertEquals("fLaCdata",output.toString())
                assertEquals(0,values!!.getAsInteger(Media.IS_PENDING).toInt())
                visible = commit
                publishing.countDown()
                check(reply.await(30,TimeUnit.SECONDS))
                // ContentResolver can return -1 on a lost IPC reply after the write committed.
                return if (cancel) 1 else -1
            }
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
                assertEquals(target,uri)
                if (visible && selection == "${Media.IS_PENDING} = 1") return 0
                deleted = true
                return 1
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               args: Array<out String>?, sort: String?) = MatrixCursor(projection).apply {
                if (visible && !deleted) addRow(arrayOf<Any>(501,"One","","",0,30000,1,"One.flac","audio/flac",8L))
            }
        })
        fun phoneIds() = runBlocking { model.phone.local!!.load(Query(Kind.LOCAL),0,10).items.map { it.id } }
        assertTrue(phoneIds().isEmpty())
        MockWebServer().use { web ->
            val source = Emby(Account(web.url("/").toString().trimEnd('/'),"test","a","test","device"))
            model.profiles = Profiles(listOf(source.account))
            model.api = source
            val song = DownloadSong(source,row)
            web.enqueue(MockResponse().setBody("fLaCdata"))
            val job = try {
                val active = checkNotNull(start(song))
                assertTrue(publishing.await(15,TimeUnit.SECONDS))
                if (cancel) model.downloads.cancel(song.key)
                active
            } finally { reply.countDown() }
            finish(job)
            assertEquals(cancel,job.isCancelled)
            assertEquals(!commit,deleted)
            assertEquals(if (commit) listOf("501") else emptyList(),phoneIds())
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val message = ShadowToast.getTextOfLatestToast()?.toString().orEmpty()
            if (cancel) assertFalse(message.contains("已保存"))
            else assertTrue(message.startsWith("DL07"))
            assertTrue(model.downloads.status.isEmpty())
            assertEquals(1,web.requestCount)
        }
    }

    @Test @Config(sdk = [30,35])
    fun truncatedTransferDeletesOnlyItsPendingRowAndRetryPublishesOnce() {
        MockWebServer().use { web ->
            val account = Account(web.url("/").toString().trimEnd('/'),"test","a","test","device")
            val source = Emby(account)
            model.profiles = Profiles(listOf(account))
            model.api = source
            val song = DownloadSong(source,row.copy(signal = TrackSignal(bytes = 8)))
            val resolver = Shadows.shadowOf(app.contentResolver)
            resolver.setNextDatabaseIdForInserts(100)
            val partial = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI,101)
            val retry = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI,102)
            val saved = java.io.ByteArrayOutputStream()
            resolver.registerOutputStream(partial,java.io.ByteArrayOutputStream())
            resolver.registerOutputStream(retry,saved)
            web.enqueue(MockResponse().setChunkedBody("fLaC",4))
            web.enqueue(MockResponse().setBody("fLaCdata"))
            finish(checkNotNull(start(song)))
            assertEquals(listOf(partial),resolver.deleteStatements.map { it.uri })
            assertTrue(resolver.updateStatements.isEmpty())
            assertTrue(model.downloads.status.isEmpty())
            finish(checkNotNull(start(song)))
            assertEquals("fLaCdata",saved.toString())
            assertEquals(2,web.requestCount)
            assertTrue(model.downloads.status.isEmpty())
            assertEquals(listOf(1,1),resolver.insertStatements.map { it.contentValues.getAsInteger(Media.IS_PENDING) })
            assertEquals(listOf(partial),resolver.deleteStatements.map { it.uri })
            val published = resolver.updateStatements.single()
            assertEquals(retry,published.uri)
            assertEquals(0,published.contentValues.getAsInteger(Media.IS_PENDING).toInt())
        }
    }
}
