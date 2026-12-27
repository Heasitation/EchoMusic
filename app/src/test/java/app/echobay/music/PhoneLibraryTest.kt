package app.echobay.music

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore.Audio.Media
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PhoneLibraryTest {
    @Test fun publicationDuringScanPreservesOldSongsAndInvalidatesOnlyTheOldSnapshot() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        PhoneLibrary(app).apply {
            favorite("31",true)
            played("31")
        }
        val library = PhoneLibrary(app)
        var queries = 0
        ShadowContentResolver.registerProviderInternal("media",object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               args: Array<out String>?, sort: String?): MatrixCursor {
                assertEquals(Media.EXTERNAL_CONTENT_URI,uri)
                assertTrue(selection.orEmpty().contains("${Media.IS_PENDING} = 0"))
                val cursor = MatrixCursor(projection)
                if (++queries > 1) cursor.addRow(arrayOf<Any>(32,"新歌","","",0,2000,1,"new.flac","audio/flac",12000L))
                cursor.addRow(arrayOf<Any>(31,"旧歌","","",0,3000,1,"old.flac","audio/flac",18000L))
                // Publish after MediaStore took the snapshot but before load can cache it.
                if (queries == 1) library.invalidate()
                return cursor
            }
            override fun getType(uri: Uri): String? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read only")
            override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        })
        suspend fun songs(kind: Kind) = library.load(Query(kind),0,20).items
        val old = songs(Kind.LOCAL).single()
        assertEquals("content://media/external/audio/media/31",audioUri(old.id).toString())
        assertTrue(old.favorite)
        assertEquals(listOf("32","31"),songs(Kind.ALL).map { it.id })
        assertEquals(old,songs(Kind.FAVORITES).single())
        assertEquals(old,songs(Kind.HISTORY).single())
        assertEquals(2,queries)
        Shadows.shadowOf(app).denyPermissions(audioPermission)
        assertTrue(runCatching { songs(Kind.LOCAL) }.exceptionOrNull() is ApiFailure)
        assertEquals(2,queries)
    }
}
