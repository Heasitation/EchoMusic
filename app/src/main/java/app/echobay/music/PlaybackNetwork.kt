@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network as AndroidNetwork
import android.net.NetworkCapabilities
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLException

internal data class LinkState(val handle: Long = 0, val wifi: Boolean = false,
                             val validated: Boolean = false, val metered: Boolean = true) {
    fun permits(wifiOnly: Boolean) = validated && (!wifiOnly || wifi)
}

internal suspend fun StateFlow<LinkState>.awaitStableLink(timeoutMs: Long = 20_000): Boolean =
    withTimeoutOrNull(timeoutMs) {
        first { candidate ->
            if (!candidate.validated) false else {
                delay(250)
                candidate == value
            }
        }
        true
    } ?: false

// Default-network callbacks are ordered on the connectivity handler. Do not
// query activeNetwork/getNetworkCapabilities from a callback: the synchronous
// snapshot may describe a different network during a Wi-Fi/cellular handover.
internal class DefaultLinkTracker {
    private val mutable = MutableStateFlow(LinkState())
    val link = mutable.asStateFlow()

    fun available(handle: Long) {
        mutable.value = LinkState(handle = handle)
    }

    fun capabilities(state: LinkState) {
        mutable.update { current -> if (current.handle == state.handle) state else current }
    }

    fun lost(handle: Long) {
        mutable.update { current -> if (current.handle == handle) LinkState() else current }
    }
}

internal class PlaybackNetwork(context: Context) : ConnectivityManager.NetworkCallback() {
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val tracker = DefaultLinkTracker()
    val link = tracker.link

    // On supported Android versions, onAvailable is followed by onCapabilitiesChanged, so
    // wait for that callback before treating the new route as validated.
    fun start() = manager.registerDefaultNetworkCallback(this)
    fun close() = manager.unregisterNetworkCallback(this)
    override fun onLost(network: AndroidNetwork) = tracker.lost(network.networkHandle)
    override fun onAvailable(network: AndroidNetwork) = tracker.available(network.networkHandle)
    override fun onCapabilitiesChanged(network: AndroidNetwork, caps: NetworkCapabilities) {
        tracker.capabilities(LinkState(network.networkHandle,
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)))
    }
}

internal fun Throwable.transportStatus(): Int? = generateSequence(this) { it.cause }.take(12)
    .firstNotNullOfOrNull {
        when (it) {
            is HttpDataSource.InvalidResponseCodeException -> it.responseCode
            is ApiFailure -> it.status
            else -> null
        }
    }

internal fun Throwable.tlsFailure() = generateSequence(this) { it.cause }.take(12)
    .any { it is SSLException || it is java.security.cert.CertificateException }

internal fun Throwable.connectionFailure(): Boolean {
    if (tlsFailure() || transportStatus() != null) return false
    return generateSequence(this) { it.cause }.take(12).any {
        it is SocketException || it is SocketTimeoutException || it is UnknownHostException ||
            it is EOFException || (it is PlaybackException && it.errorCode in setOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
    }
}

private fun serverDelay(value: String): Long? {
    val seconds = value.trim().toLongOrNull()
    if (seconds != null) return if (seconds in 0..10) seconds * 1000 else null
    return runCatching {
        val date = ZonedDateTime.parse(value.trim(),DateTimeFormatter.RFC_1123_DATE_TIME)
        (date.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0).takeIf { it <= 10000 }
    }.getOrNull()
}

// Budget by Media3 load task, even if the extractor makes partial progress
// and resets errorCount. A seek that starts another task has its own budget.
internal class PlaybackRetry : DefaultLoadErrorHandlingPolicy(2) {
    private val attempts = mutableMapOf<Long,Int>()

    @Synchronized override fun onLoadTaskConcluded(loadTaskId: Long) {
        attempts.remove(loadTaskId)
    }

    override fun getFallbackSelectionFor(options: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): LoadErrorHandlingPolicy.FallbackSelection? = null

    @Synchronized override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val failure = loadErrorInfo.exception
        val task = loadErrorInfo.loadEventInfo.loadTaskId
        val count = maxOf(loadErrorInfo.errorCount,(attempts[task] ?: 0) + 1)
        if (count > 2 || failure.tlsFailure()) return C.TIME_UNSET
        val status = failure.transportStatus()
        val delay = when (status) {
            429 -> if (count == 1) 1500L else return C.TIME_UNSET
            408,500,502,503,504 -> if (count == 1) 500L else 1500L
            null -> if (failure.connectionFailure()) {
                if (count == 1) 350L else 1200L
            } else return C.TIME_UNSET
            else -> return C.TIME_UNSET
        }
        val hint = generateSequence<Throwable>(failure) { it.cause }.take(12)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            ?.headerFields?.entries?.firstOrNull { it.key.equals("Retry-After",true) }?.value?.firstOrNull()
        val wait = if (hint == null) delay else maxOf(delay,serverDelay(hint) ?: return C.TIME_UNSET)
        attempts[task] = count
        return wait
    }
}
