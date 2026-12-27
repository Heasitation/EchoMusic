@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackNetworkTest {
    private val policy = PlaybackRetry()
    private val spec = DataSpec(Uri.parse("https://music.example.org/audio")).subrange(4096)
    private fun http(status: Int, wait: String? = null) =
        HttpDataSource.InvalidResponseCodeException(status,null,null,
            if (wait == null) emptyMap() else mapOf("retry-after" to listOf(wait)),spec,byteArrayOf())
    private fun retry(error: IOException, task: Long = 1L) = policy.getRetryDelayMsFor(
        LoadErrorInfo(LoadEventInfo(task,spec,0),MediaLoadData(C.DATA_TYPE_MEDIA),error,1))

    @Test fun retryBudgetSurvivesPartialReadsButNotNewSeekTask() {
        assertEquals(500L,retry(http(503)))
        assertEquals(1500L,retry(http(500)))
        assertEquals(C.TIME_UNSET,retry(http(502)))
        assertEquals(350L,retry(SocketTimeoutException(),2))
        assertEquals(1200L,retry(SocketTimeoutException(),2))
        assertEquals(C.TIME_UNSET,retry(SocketTimeoutException(),2))
        policy.onLoadTaskConcluded(2)
    }

    @Test fun throttleHonorsRetryAfterAndNeverRetriesEarly() {
        assertEquals(3000L,retry(http(429,"3")))
        assertEquals(C.TIME_UNSET,retry(http(429,"3")))
        assertEquals(C.TIME_UNSET,retry(http(503,"120"),2))
        assertEquals(C.TIME_UNSET,retry(http(429,"invalid"),3))
        assertEquals(1500L,retry(http(429),4))
    }

    @Test fun fatalFailuresCannotBecomeNetworkReconnects() {
        for (error in listOf(http(401),http(403),http(404),http(416),
                IOException(SSLHandshakeException("certificate")),ApiFailure(403,"denied"))) {
            assertFalse(error.connectionFailure())
            assertEquals(C.TIME_UNSET,retry(error))
        }
    }

    @Test fun defaultNetworkHandoverIgnoresStaleCallbacks() {
        val tracker = DefaultLinkTracker()
        val wifi = LinkState(1,true,true,false)
        val mobile = LinkState(2,false,true,true)
        tracker.available(1)
        assertFalse(tracker.link.value.permits(false))
        tracker.capabilities(wifi)
        assertTrue(tracker.link.value.permits(true))

        tracker.available(2)
        assertEquals(LinkState(handle = 2),tracker.link.value)
        tracker.capabilities(wifi)
        tracker.lost(1)
        assertFalse(tracker.link.value.permits(false))
        assertEquals(2L,tracker.link.value.handle)
        tracker.capabilities(mobile)
        assertTrue(tracker.link.value.permits(false))
        assertFalse(tracker.link.value.permits(true))
        tracker.lost(2)
        assertEquals(LinkState(),tracker.link.value)
        tracker.capabilities(mobile)
        assertEquals(LinkState(),tracker.link.value)
    }

    @Test fun handoverWaitsForStableNetworkAndHonorsWifiOnly() = runBlocking {
        val wifi = LinkState(1,true,true,false)
        val mobile = LinkState(2,false,true,true)
        val link = MutableStateFlow(LinkState())
        assertFalse(link.value.permits(false))
        assertFalse(mobile.permits(true))
        assertTrue(mobile.permits(false))
        assertTrue(wifi.permits(true))
        assertFalse(link.awaitStableLink(20))
        val recovery = async(start = CoroutineStart.UNDISPATCHED) { link.awaitStableLink(3000) }
        link.value = wifi
        delay(50)
        link.value = LinkState()
        delay(280)
        assertFalse(recovery.isCompleted)
        link.value = mobile
        assertTrue(recovery.await())
        link.value = LinkState()
        val cancelled = launch { link.awaitStableLink() }
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)
    }
}
