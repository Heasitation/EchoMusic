package app.echobay.music

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IssueTest {
    private val privateText = "https://private.example/file?api_key=sample-session"

    @Test fun codesAreStableAndNestedTransportMessagesStayPrivate() {
        for ((cause,code) in listOf(
            UnknownHostException(privateText) to "N01", SocketTimeoutException(privateText) to "N02",
            SSLHandshakeException(privateText) to "N03", ConnectException(privateText) to "N04",
            SecurityException(privateText) to "F01", FileNotFoundException(privateText) to "F02",
            JSONException(privateText) to "D01", IllegalArgumentException(privateText) to "E01"
        )) {
            val message = IOException(privateText,cause).userMessage()
            assertTrue(message.startsWith("$code · "))
            assertFalse(message.contains("private"))
            assertFalse(message.contains("sample-session"))
        }
    }

    @Test fun validationShowsOnlyAppAuthoredHints() {
        assertEquals("请检查线路地址",IllegalArgumentException(privateText).inputHint("请检查线路地址"))
        val failure = runCatching { lineAddress("music.example","https://music.example") }.exceptionOrNull()
        assertEquals("该地址已是默认线路",(failure as IllegalArgumentException).inputHint("请检查线路地址"))
    }

    @Test fun playbackReportsRealHttpResponseWithoutServiceTextOrUrl() {
        MockWebServer().use { web ->
            web.enqueue(MockResponse().setResponseCode(403).setBody(privateText))
            val data = OkHttpDataSource.Factory(Network.streamClient { null }).createDataSource()
            val cause = runCatching {
                data.open(DataSpec(android.net.Uri.parse(web.url("/audio?sig=private").toString())))
            }.exceptionOrNull()
            data.close()
            val error = PlaybackException(privateText,cause,PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            val message = error.playbackMessage(true)
            assertTrue(message.startsWith("P2004 · HTTP 403"))
            assertFalse(message.contains("private"))
        }
    }

    @Test fun localPlaybackDoesNotOfferQualityOrShowHttpForMissingFile() {
        val error = PlaybackException(privateText,FileNotFoundException(privateText),
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        val message = error.playbackMessage(false)
        assertTrue(message.startsWith("P2005 · F02"))
        assertFalse(message.contains("音质") || message.contains("HTTP") || message.contains("private"))
    }
}
