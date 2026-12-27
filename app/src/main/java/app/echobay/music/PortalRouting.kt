package app.echobay.music

import okhttp3.*
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

data class PortalRoute(val id: String, val label: String)

internal fun List<PortalRoute>.packRoutes() = JSONArray().also { out ->
    forEach { out.put(JSONArray().put(it.id).put(it.label)) }
}

internal fun unpackRoutes(rows: JSONArray?): List<PortalRoute> =
    (0 until (rows?.length() ?: 0)).mapNotNull { i ->
        val row = rows?.optJSONArray(i) ?: return@mapNotNull null
        val id = row.optString(0)
        if (id.matches(Regex("ep_[A-Za-z0-9_-]+"))) PortalRoute(id,row.optString(1)) else null
    }.distinctBy { it.id }

// Only source IDs and labels travel with a queue item. The synthetic URL is
// consumed by the application interceptor before any network request.
internal fun HttpUrl.withRoutes(routes: List<PortalRoute>, pinned: String = "", skip: Set<String> = emptySet()): HttpUrl {
    if (routes.isEmpty() || pathSegments.last() != "portal-stream") return this
    val allowed = routes.filter { it.id !in skip && (pinned.isEmpty() || it.id == pinned) }
    require(allowed.isNotEmpty())
    return newBuilder().setQueryParameter("ccRoutes",allowed.packRoutes().toString()).build()
}

internal object PortalRouting {
    private class History<K,V> : LinkedHashMap<K,V>(128,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K,V>?) = size > 512
    }
    private data class Score(val until: Long, val millis: Long)
    private val scores = History<Pair<String,String>,Score>()
    private val sessions = History<String,String>()
    @Synchronized fun active(session: String) = sessions[session]

    @Synchronized private fun ranked(group: String, routes: List<PortalRoute>): List<PortalRoute> {
        val now = System.nanoTime()
        return routes.sortedWith(compareBy<PortalRoute> {
            (scores[group to it.label]?.until ?: Long.MIN_VALUE) > now
        }.thenBy { scores[group to it.label]?.millis ?: Long.MAX_VALUE })
    }

    @Synchronized private fun record(group: String, session: String, route: PortalRoute, started: Long, ok: Boolean) {
        val key = group to route.label
        val now = System.nanoTime()
        if (ok) {
            sessions[session] = route.id
            val elapsed = TimeUnit.NANOSECONDS.toMillis(now - started)
            val previous = scores[key]?.millis?.takeIf { it != Long.MAX_VALUE }
            scores[key] = Score(Long.MIN_VALUE,previous?.let { (it * 3 + elapsed) / 4 } ?: elapsed)
        } else scores[key] = Score(now + TimeUnit.SECONDS.toNanos(60),Long.MAX_VALUE)
    }

    private fun hasAudio(response: Response): Boolean {
        val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        if (!response.isSuccessful || response.code == 204 || type in setOf("text/html","application/json")) return false
        // Buffer one byte without consuming it. Some gateways send 200 before
        // they know whether their upstream will provide any data.
        return try { response.body?.source()?.request(1L) == true } catch (_: IOException) { false }
    }

    fun open(chain: Interceptor.Chain, owner: Account, client: OkHttpClient, network: String): Response {
        val request = chain.request()
        val url = request.url
        val id = url.pathSegments.dropLast(1).last()
        val session = url.queryParameter("PlaySessionId").orEmpty()
        val guard = PortalGuard(url,owner.token)
        val group = owner.keyId + "|" + network
        val routes = url.queryParameter("ccRoutes")?.let { unpackRoutes(JSONArray(it)) }
            .orEmpty().ifEmpty { listOf(PortalRoute(id,id)) }
        val previous = active(session)
        // A byte offset from one encode cannot be reused with another encode.
        val partial = request.header("Range")?.let { !it.startsWith("bytes=0-") } == true
        val ordered = if (partial && previous != null) routes.filter { it.id == previous }
            else ranked(group,routes).sortedByDescending { it.id == previous }
        var last: IOException = IOException("没有可用的播放线路")
        val tried = hashSetOf<HttpUrl>()
        for (route in ordered) {
            if (chain.call().isCanceled()) throw IOException("取消播放")
            val started = System.nanoTime()
            val addresses = try {
                portalStreams(owner,route.id,client,request.tag(WarmCalls::class.java))
            } catch (e: IOException) {
                if (e.tlsFailure() || e.transportStatus() in setOf(401,403,429)) throw e
                last = e
                emptyList()
            }
            for (address in addresses) {
                if (!tried.add(address)) continue
                if (chain.call().isCanceled()) throw IOException("取消播放")
                val stream = Request.Builder().url(address).tag(PortalGuard::class.java,guard).apply {
                    for (key in listOf("Range","If-Range","Accept","Accept-Encoding","User-Agent"))
                        request.header(key)?.let { header(key,it) }
                }.build()
                val response = try {
                    chain.withConnectTimeout(6,TimeUnit.SECONDS).withReadTimeout(10,TimeUnit.SECONDS).proceed(stream)
                }
                    catch (e: IOException) { if (e.tlsFailure()) throw e; last = e; continue }
                if (response.code in setOf(401,403,429,416)) return response
                if (hasAudio(response)) {
                    record(group,session,route,started,true)
                    return response
                }
                last = if (response.isSuccessful) IOException("播放线路未返回音频")
                    else ApiFailure(response.code,"播放线路暂不可用")
                response.close()
            }
            record(group,session,route,started,false)
        }
        throw last
    }
}
