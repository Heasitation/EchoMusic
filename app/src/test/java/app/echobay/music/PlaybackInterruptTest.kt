@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.upstream.Loader
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PlaybackInterruptTest {
    @Test fun loaderInterruptReleasesOldPlaybackRead() = interruptAt(0)

    @Test fun loaderInterruptAlsoCancelsAnIgnoredRangeDuringOpen() = interruptAt(2)

    private fun interruptAt(offset: Long) {
        MockWebServer().use { web ->
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val canceled = CountDownLatch(1)
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    canceled.countDown()
                    release.countDown()
                }
            }).addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().url.encodedPath != "/slow") return@addInterceptor response
                val body = checkNotNull(response.body)
                // A socket may ignore Thread.interrupt(). Keep this read blocked
                // until the underlying HTTP Call is canceled, even during skipFully.
                val source = object : ForwardingSource(body.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reading.countDown()
                        while (release.count > 0) {
                            try { release.await() } catch (_: InterruptedException) { }
                        }
                        throw IOException("closed")
                    }
                }
                response.newBuilder().body(source.buffer().asResponseBody(body.contentType(),body.contentLength())).build()
            }.build()
            val cache = QueueCache(ApplicationProvider.getApplicationContext<TideApp>(),client)
            val source = cache.playback { "one" }.createDataSource()
            val loader = Loader("Seek")
            val spec = DataSpec(Uri.parse(web.url("/slow").toString())).subrange(offset)
            web.enqueue(MockResponse().setBody("first"))
            val load = object : Loader.Loadable {
                override fun cancelLoad() = Unit
                override fun load() {
                    try {
                        source.open(spec)
                        source.read(ByteArray(5),0,5)
                    } finally {
                        source.close()
                        finished.countDown()
                    }
                }
            }
            val callback = object : Loader.Callback<Loader.Loadable> {
                override fun onLoadCompleted(loadable: Loader.Loadable, elapsed: Long, duration: Long) = fail()
                override fun onLoadCanceled(loadable: Loader.Loadable, elapsed: Long, duration: Long, released: Boolean) = Unit
                override fun onLoadError(loadable: Loader.Loadable, elapsed: Long, duration: Long,
                                         error: IOException, count: Int) = Loader.DONT_RETRY_FATAL
            }
            try {
                loader.startLoading(load,callback,0)
                assertTrue("body never opened",reading.await(15,TimeUnit.SECONDS))
                loader.cancelLoading()
                assertTrue("old HTTP call was left alive",canceled.await(5,TimeUnit.SECONDS))
                assertTrue("read still blocked",finished.await(5,TimeUnit.SECONDS))
                web.enqueue(MockResponse().setBody("second"))
                try {
                    source.open(DataSpec(Uri.parse(web.url("/next").toString())))
                    assertEquals("second",String(DataSourceUtil.readToEnd(source)))
                } finally { source.close() }
                assertEquals(2,web.requestCount)
            } finally {
                release.countDown()
                loader.release()
            }
        }
    }
}
