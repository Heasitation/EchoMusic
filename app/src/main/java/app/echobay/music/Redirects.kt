package app.echobay.music

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

private fun HttpUrl.containsLogin(token: String): Boolean = token.isNotBlank() &&
    (pathSegments.any { token in it } || (0 until querySize).any { i ->
        token in queryParameterName(i) || token in queryParameterValue(i).orEmpty()
    })

// A Location can echo a service key even after authentication headers are dropped.
private fun HttpUrl.exposesLogin(initial: HttpUrl, token: String?): Boolean =
    (token != null && containsLogin(token)) ||
        initial.queryParameterValues("api_key").any { key -> key != null && containsLogin(key) }

// Portal media requests deliberately have no authentication header. Keep the
// check local to the interceptor, including after a switch to a signed CDN URL.
internal class PortalGuard(private val origin: HttpUrl, private val token: String) {
    fun rejects(url: HttpUrl): Boolean =
        (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port) &&
            url.containsLogin(token)
}

// Application interceptor: follow-ups share the original Call's cancellation and timeout.
// OkHttp's automatic redirects cannot scope custom Emby headers or replay 307 POSTs.
internal enum class Redirects : Interceptor {
    API, DOWNLOAD, MEDIA;

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val guard = request.tag(PortalGuard::class.java)
        if (guard != null) request = request.newBuilder().tag(PortalGuard::class.java,null).build()
        val initial = request.url
        val token = request.header("X-Emby-Token")
        val root = initial.encodedPath.substringBeforeLast("/emby/") + "/emby/"
        // The media client also loads artwork. Only a playback request can opt
        // into an HTTP media hop, never a redirect that merely looks like audio.
        val playback = this == MEDIA && (request.method == "GET" || request.method == "HEAD") &&
            (guard != null || initial.encodedPath.startsWith(root + "Audio/"))
        val visited = mutableSetOf(initial)
        var trusted = initial.encodedPath.startsWith(root)
        while (true) {
            val response = chain.proceed(request)
            val code = response.code
            if (code !in listOf(301,302,303,307,308)) return response
            response.use {
                fun stop(id: String, reason: String): Nothing = throw ApiFailure(Issue("$id · HTTP $code",reason),code)
                val location = it.header("Location")?.trim()?.takeIf(String::isNotEmpty)
                val target = location?.let(request.url::resolve)?.newBuilder()?.fragment(null)?.build()
                    ?: stop("R01","跳转地址缺失或无效，请联系服务商")
                if (target.username.isNotEmpty() || target.password.isNotEmpty() ||
                    request.url.isHttps && !target.isHttps && !playback)
                    stop("R02","跳转地址不安全，请检查服务线路")
                if (!visited.add(target) || visited.size > 6)
                    stop("R03","跳转循环或次数过多，请换线路")
                trusted = trusted && target.scheme == initial.scheme && target.host == initial.host &&
                    target.port == initial.port && target.encodedPath.startsWith(root)
                if (this == API && !trusted)
                    stop("R04","接口跳出了当前服务，请使用服务商的最终地址")
                if (request.method !in listOf("GET","HEAD") && (code !in 307..308 || !trusted))
                    stop("R05","无法安全重发请求，请使用最终服务地址")
                if (this == DOWNLOAD && target.pathSegments.any {
                        it.lowercase() in setOf("login","login.html","signin","authenticatebyname")
                    }) stop("R06","下载跳转至登录页，请重新登录")
                if (guard?.rejects(target) == true || (!trusted && target.exposesLogin(initial,token)))
                    stop("R07","跳转地址包含登录凭据，请换线路")
                request = if (trusted) {
                    request.newBuilder().url(target).build()
                } else {
                    // Only the Location's own signed URL and transfer headers may leave the service.
                    Request.Builder().url(target).method(request.method,null).apply {
                        for (key in listOf("Range","If-Range","Accept","Accept-Encoding","User-Agent"))
                            request.header(key)?.let { value -> header(key,value) }
                    }.build()
                }
            }
        }
    }
}
