package app.echobay.music

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ServerLine(val url: String, val label: String, val proxy: Boolean = false)

data class ServerLines(
    val serverId: String = "",
    val extra: List<ServerLine> = emptyList(),
    val selected: String? = null,
    val automatic: Boolean = false,
    val defaultName: String = ""
) {
    fun json() = JSONObject().put("server",serverId).put("selected",selected).put("auto",automatic)
        .put("defaultName",defaultName)
        .put("items",JSONArray().apply {
            extra.forEach { put(JSONObject().put("url",it.url).put("label",it.label).put("proxy",it.proxy)) }
        })

    companion object {
        fun decode(data: JSONObject?, base: String): ServerLines {
            if (data == null) return ServerLines()
            val id = data.optString("server")
            val rows = data.optJSONArray("items") ?: JSONArray()
            val extra = (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val url = runCatching { lineAddress(row.getString("url"),base) }.getOrNull() ?: return@mapNotNull null
                ServerLine(url,row.optString("label"),row.optBoolean("proxy"))
            }.distinctBy { it.url }
            val selected = data.optString("selected").takeIf { id.isNotBlank() && extra.any { line -> line.url == it } }
            return ServerLines(id,extra,selected,data.optBoolean("auto") && extra.isNotEmpty(),
                data.optString("defaultName").trim())
        }
    }
}

internal val Account.endpoint get() = lines.selected ?: base
internal val Account.defaultLine get() = ServerLine(base,lines.defaultName.ifBlank { "默认线路" })
internal val Account.allLines get() = listOf(defaultLine) + lines.extra
internal val Account.currentLine get() = lines.extra.firstOrNull { it.url == lines.selected } ?: defaultLine

// Store drafts without contacting the server. Only a verified address may become selected.
internal fun Account.editLine(previous: ServerLine?, input: String, name: String, proxy: Boolean): ServerLines {
    val label = name.trim().replace(Regex("[\r\n]+")," ")
    if (previous?.url == base) return lines.copy(defaultName = label)
    val url = lineAddress(input,base)
    val index = lines.extra.indexOfFirst { it == previous }
    requireInput(previous == null || index >= 0) { "线路已变更，请重新打开" }
    requireInput(lines.extra.none { it.url == url && it != previous }) { "该线路已存在" }
    val line = ServerLine(url,label.ifBlank { url.substringAfter("://") },proxy)
    val updated = lines.extra.toMutableList()
    if (index < 0) updated.add(line) else updated[index] = line
    return lines.copy(extra = updated,selected = lines.selected?.takeIf { id -> updated.any { it.url == id } })
}

internal fun lineAddress(input: String, base: String): String {
    requireInput(input.isNotBlank() && input.none { it == '?' || it == '#' }) { "请填写不带查询参数的线路地址" }
    val url = address(input)
    requireInput(url != base) { "该地址已是默认线路" }
    requireInput(!base.startsWith("https://") || url.startsWith("https://")) { "请使用 HTTPS 线路" }
    return url
}

internal data class LineCheck(val id: String = "", val delayMs: Long? = null, val mbps: Double? = null,
                              val error: String? = null, val speedError: String? = null) {
    val valid get() = delayMs != null && error == null && id.isNotBlank()
}

internal data class LineReport(val serverId: String, val results: Map<String,LineCheck>) {
    fun best(current: String, excludeCurrent: Boolean = false): String? {
        val valid = results.entries.filter { (url, check) ->
            check.valid && check.id == serverId && (!excludeCurrent || url != current)
        }
        // Only compare throughput when every candidate supports the same test.
        val compareSpeed = valid.all { it.value.mbps != null }
        return valid.minWithOrNull(compareBy<Map.Entry<String,LineCheck>> {
            if (compareSpeed) -it.value.mbps!! else 0.0
        }.thenBy { it.value.delayMs }.thenBy { it.key != current })?.key
    }
}

internal class LineTester(private val http: OkHttpClient = Network.api.newBuilder()
    .callTimeout(5,TimeUnit.SECONDS).build()) {
    private val permits = Semaphore(3)

    private fun identity(url: String): LineCheck {
        val request = Request.Builder().url("$url/emby/System/Info/Public")
            .header("Cache-Control","no-cache").build()
        val start = System.nanoTime()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use LineCheck(error = httpIssue(response.code).text)
            val data = response.peekBody(65536).string()
            val elapsed = (System.nanoTime()-start)/1_000_000
            val id = JSONObject(data).optString("Id").trim()
            if (id.isBlank() || id == "null") LineCheck(error = "L01 · 未返回服务 ID")
            else LineCheck(id,elapsed)
        }
    }

    // A successful HTML login page or a partial response is not a speed sample.
    private fun speed(url: String): Double? {
        val size = 262144
        val request = Request.Builder().url("$url/emby/Playback/BitrateTest?Size=$size")
            .header("Cache-Control","no-cache").header("Accept-Encoding","identity").build()
        val start = System.nanoTime()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiFailure(httpIssue(response.code),response.code)
            if (response.body?.contentType()?.type != "application" ||
                response.body?.contentType()?.subtype != "octet-stream") return@use null
            if (response.peekBody(size+1L).bytes().size != size) return@use null
            val ns = System.nanoTime()-start
            if (ns <= 0) null else size * 8000.0 / ns
        }
    }

    suspend fun check(account: Account, throughput: Boolean = false): LineReport = coroutineScope {
        // These calls never use the authenticated streaming client or include a user token.
        val checks = account.allLines.map { line ->
            async(Dispatchers.IO) {
                line.url to permits.withPermit {
                    try { identity(line.url) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { LineCheck(error = e.issue(Issue("L04","线路连接失败")).text) }
                }
            }
        }.awaitAll().toMap()
        val expected = account.lines.serverId.ifBlank { checks.getValue(account.base).id }
        val results = checks.mapValues { (url, result) ->
            when {
                !result.valid -> result
                expected.isBlank() -> result.copy(error = "L02 · 请先连通默认线路以核对服务")
                result.id != expected -> result.copy(error = "L03 · 服务 ID 不一致")
                !throughput -> result
                else -> withContext(Dispatchers.IO) {
                    try {
                        speed(url)?.let { result.copy(mbps = it) }
                            ?: result.copy(speedError = "L05 · 未获得有效测速样本")
                    } catch (e: java.io.IOException) {
                        result.copy(speedError = e.issue(Issue("L06","测速中断")).text)
                    }
                }
            }
        }
        LineReport(expected,results)
    }
}
