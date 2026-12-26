@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import org.json.JSONException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

// Only app-authored hints and numeric status codes belong here. Never display a raw
// exception, server body, file path or signed URL from the underlying transport.
internal data class Issue(val code: String, val hint: String) {
    val text get() = "$code · $hint"
}

// Validation text is written by the app. Platform exceptions can include the original input.
internal class InputError(val hint: String) : IllegalArgumentException(hint)

internal inline fun requireInput(valid: Boolean, hint: () -> String) {
    if (!valid) throw InputError(hint())
}

internal fun IllegalArgumentException.inputHint(fallback: String) = (this as? InputError)?.hint ?: fallback

class ApiFailure internal constructor(internal val issue: Issue, val status: Int? = null) :
    IOException(issue.hint) {
    constructor(status: Int, hint: String) : this(Issue("HTTP $status",hint),status)
}

internal fun httpIssue(status: Int, fallback: String = "服务请求失败，请稍后重试") =
    Issue("HTTP $status",when (status) {
        401 -> "登录已失效，请重新登录"
        403 -> "服务商拒绝访问，请检查账号权限"
        404 -> "未找到资源，请刷新或换源"
        408,504 -> "服务响应超时，请换线路重试"
        429 -> "请求过于频繁，请稍后再试"
        in 500..599 -> "服务暂不可用，请稍后重试"
        else -> fallback
    })

internal fun Throwable.issue(fallback: Issue = Issue("E01","操作失败，请重试")): Issue {
    val causes = generateSequence(this) { it.cause }.take(10).toList()
    for (cause in causes) when (cause) {
        is ApiFailure -> return cause.issue
        is HttpDataSource.InvalidResponseCodeException -> return httpIssue(cause.responseCode)
    }
    for (cause in causes) when (cause) {
        is UnknownHostException -> return Issue("N01","找不到服务器，请检查域名和网络")
        is InterruptedIOException -> return Issue("N02","连接或读取超时，请换线路重试")
        is SSLException, is java.security.cert.CertificateException -> return Issue("N03","安全连接失败，请检查证书和服务地址")
        is ConnectException, is NoRouteToHostException -> return Issue("N04","无法连接，请检查网络和端口")
        is SocketException -> return Issue("N05","连接中断，请换线路重试")
        is JSONException -> return Issue("D01","返回格式不兼容，请确认服务地址")
        is SecurityException -> return Issue("F01","访问被拒绝，请检查系统权限")
        is FileNotFoundException -> return Issue("F02","无法打开文件，请检查位置和权限")
    }
    return fallback
}

fun Throwable.userMessage(): String = issue().text

internal fun PlaybackException.playbackMessage(remote: Boolean): String {
    val hint = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "网络超时，请换线路重试"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "网络连接失败，请换线路重试"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "请检查音乐读取权限"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "找不到文件，请刷新音乐库"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "服务响应异常，请换线路重试"
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "请改用 HTTPS 线路"
        in 3000..4999 -> if (remote) "音频解析或解码失败，请切换音质" else "无法解码，请检查本地文件"
        in 5000..5999 -> "音频输出失败，请尝试系统输出"
        else -> if (remote) "播放失败，可重试或切换音质" else "本地文件无法播放，点击重试"
    }
    val playback = Issue("P$errorCode",hint)
    val reason = issue(playback)
    return if (reason == playback) playback.text else "${playback.code} · ${reason.text}"
}
