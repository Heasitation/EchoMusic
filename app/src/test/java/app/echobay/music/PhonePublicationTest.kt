package app.echobay.music

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore.Audio.Media
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35], qualifiers = "zh-rCN-w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhonePublicationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun downloadRefreshesOpenPhoneList() = publish()
    @Test fun downloadDuringFirstQueryReplacesOldSnapshot() = publish(blockFirst = true)
    @Test fun downloadRefreshesOnlyPhoneMatchesInMixedSearch() = publish(search = true)

    private fun publish(search: Boolean = false, blockFirst: Boolean = false) {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        app.prefs.edit().putBoolean("phone.enabled",true).apply()
        val model = MusicModel(app)
        val target = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI,32)
        val stream = ByteArrayOutputStream()
        Shadows.shadowOf(app.contentResolver).registerOutputStream(target,stream)
        val reads = AtomicInteger()
        val publications = AtomicInteger()
        val searches = AtomicInteger()
        val captured = CountDownLatch(1)
        val release = CountDownLatch(if (blockFirst) 1 else 0)
        // Simulate a provider that does not notify the writer of its own changes.
        ShadowContentResolver.registerProviderInternal("media",object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               args: Array<out String>?, sort: String?): MatrixCursor {
                assertEquals(Media.EXTERNAL_CONTENT_URI,uri)
                val cursor = MatrixCursor(projection)
                if (publications.get() > 0) cursor.addRow(arrayOf<Any>(32,"新歌","","",0,2000,1,"new.flac","audio/flac",8L))
                cursor.addRow(arrayOf<Any>(31,"旧歌","","",0,3000,1,"old.flac","audio/flac",18000L))
                if (reads.incrementAndGet() == 1) {
                    captured.countDown()
                    check(release.await(30,TimeUnit.SECONDS))
                }
                return cursor
            }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                check(values!!.getAsInteger(Media.IS_PENDING) == 1)
                return target
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
                check(uri == target && values!!.getAsInteger(Media.IS_PENDING) == 0)
                check(stream.toString() == "fLaCdata")
                publications.incrementAndGet()
                return 1
            }
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("unexpected delete")
        })
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path!!.endsWith("/Download"))
                        return MockResponse().setHeader("Content-Type","audio/flac").setBody("fLaCdata")
                    if (request.requestUrl!!.queryParameter("SearchTerm") == "歌") {
                        searches.incrementAndGet()
                        return MockResponse().setBody("""{"Items":[{"Id":"remote","Name":"云歌","Type":"Audio"}],"TotalRecordCount":1}""")
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            val remote = Emby(Account(web.url("/line").toString(),"demo","u","test","device"))
            model.profiles = Profiles(listOf(remote.account))
            model.api = if (search) remote else localSource(app)
            val row = Entry("x","新歌","","",null,2000L,false,"FLAC","Audio",1)
            fun await(done: () -> Boolean) = compose.waitUntil(10000) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                done()
            }
            fun has(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            try {
                compose.setContent { MaterialTheme(colorScheme = theme) {
                    Column {
                        DownloadAction(model,remote,row)
                        if (search) SongSearch(model,"歌") {} else Songs(model,Query(Kind.LOCAL),null) { _,_ -> }
                    }
                } }
                await { captured.count == 0L && (blockFirst || has("旧歌")) && (!search || has("云歌")) }
                compose.onNodeWithText("下载原曲").performClick()
                await { publications.get() == 1 && model.downloads.status.isEmpty() }
            } finally { release.countDown() }
            await { has("新歌") }
            compose.onNodeWithText("旧歌").assertIsDisplayed()
            compose.onNodeWithText("新歌").assertIsDisplayed()
            if (search) compose.onNodeWithText("云歌").assertIsDisplayed()
            assertEquals(if (search) 1 else 0,searches.get())
            assertEquals(2,reads.get())
        }
    }
}
