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

internal class PlaybackNetwork(context: Context) : ConnectivityManager.NetworkCallback() {
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val link = MutableStateFlow(LinkState())
    private fun refresh() {
        val network = manager.activeNetwork
        val caps = manager.getNetworkCapabilities(network)
        link.value = if (network == null || caps == null) LinkState() else LinkState(
            network.networkHandle,caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
    fun start() {
        refresh()
        manager.registerDefaultNetworkCallback(this)
    }
    fun close() = manager.unregisterNetworkCallback(this)
    override fun onLost(network: AndroidNetwork) = refresh()
    override fun onAvailable(network: AndroidNetwork) = refresh()
    override fun onCapabilitiesChanged(network: AndroidNetwork, caps: NetworkCapabilities) = refresh()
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
