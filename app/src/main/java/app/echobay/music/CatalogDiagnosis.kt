package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

// Reduce each response to counts on-device. No server text, IDs, paths or URLs in the report.
private fun JSONArray?.objects() = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }
internal fun JSONObject.strm() = optString("Container").equals("strm",true) ||
    optString("Path").substringBefore('?').substringBefore('#').endsWith(".strm",true)

internal fun catalogSample(items: JSONArray): String {
    val rows = items.objects()
    if (items.length() == 0) return "返回空列表"
    var links = 0
    var rejected = 0
    var streams = 0
    var video = 0
    var folders = 0
    var songs = 0
    for (item in rows) {
        val sources = item.optJSONArray("MediaSources").objects() + item
        val tracks = sources.flatMap { it.optJSONArray("MediaStreams").objects() }
        val song = item.isSong()
        if (song) songs++
        if (item.optBoolean("IsFolder")) folders++
        if (sources.any { it.strm() }) {
            links++
            if (!song) rejected++
        }
        if (tracks.any { it.optString("Type").equals("Audio",true) }) streams++
        if (item.optString("MediaType").equals("Video",true) ||
            item.optString("Type").lowercase() in setOf("movie","episode","musicvideo","video","series") ||
            tracks.any { it.optString("Type").equals("Video",true) && !it.optBoolean("IsImage") &&
                it.optString("Codec").lowercase() !in setOf("mjpeg","png","jpeg") }) video++
    }
    return "返回 ${items.length()} 条，识别单曲 $songs，文件夹 $folders，视频标记 $video\n" +
        "含音轨 $streams，STRM 标记 $links，其中未识别为单曲 $rejected"
}

internal suspend fun Emby.diagnoseCatalog(): String = withContext(Dispatchers.IO) {
    require(local == null && sources.isEmpty())
    if (account.portalMusic) {
        return@withContext try {
            val page = PortalMusic(this@diagnoseCatalog).load(Query(Kind.ALL),0,8)
            "CC Play 音乐目录 · 本次读取 ${page.items.size} 首歌曲。" +
                if (page.exactTotal) "已读完目录。" else "目录仍有后续内容。"
        } catch (e: CancellationException) { throw e }
        catch (e: ApiFailure) { "CC Play 音乐目录 · HTTP ${e.status}" }
        catch (_: org.json.JSONException) { "CC Play 音乐目录 · 返回格式不兼容" }
        catch (_: Exception) { "CC Play 音乐目录 · 连接失败" }
    }
    val report = mutableListOf<String>()
    val path = "Users/${account.user}"
    suspend fun sample(label: String, endpoint: String, args: Map<String,String>): JSONArray? {
        ensureActive()
        return try {
            request(endpoint,args).getJSONArray("Items")
        } catch (e: CancellationException) { throw e }
        catch (e: ApiFailure) {
            report.add("$label · ${e.issue.text}")
            if (e.status in setOf(401,403,429)) throw e
            null
        } catch (_: org.json.JSONException) { report.add("$label · D01 · 返回格式不兼容"); null }
    }

    val common = mapOf("Recursive" to "true","StartIndex" to "0","Limit" to "30",
        "Fields" to "MediaStreams,MediaSources,Path","EnableImages" to "false")
    suspend fun check(label: String, args: Map<String,String>, endpoint: String = "$path/Items") {
        val items = sample(label,endpoint,args) ?: return
        report.add("$label · " + catalogSample(items))
    }
    try {
        val views = sample("媒体库","$path/Views",emptyMap())
        val music = views.objects().filter { it.optString("CollectionType").equals("music",true) }
        if (views != null) report.add("可见媒体库 ${views.length()} 个，音乐库 ${music.size} 个")
        check("单曲类型",common + ("IncludeItemTypes" to "Audio"))
        check("音频媒体",common + ("MediaTypes" to "Audio"))
        check("共享条目接口",common + mapOf("MediaTypes" to "Audio","UserId" to account.user),"Items")
        // Compare with unfiltered contents only in explicitly designated music libraries.
        for ((index,view) in music.take(3).withIndex()) {
            val id = view.optString("Id").takeIf { it.isNotBlank() && it != "null" } ?: continue
            check("音乐库 ${index+1} · 不限类型",common + ("ParentId" to id))
        }
    } catch (e: CancellationException) { throw e }
    catch (_: ApiFailure) { report.add("服务拒绝请求，已停止检查") }
    catch (e: Exception) { report.add("检查未完成 · " + e.userMessage()) }
    report.joinToString("\n\n")
}

@Composable internal fun CatalogDiagnosis(api: Emby) {
    var open by remember(api) { mutableStateOf(false) }
    PulseTextButton({ open = true }) { Text("诊断曲库") }
    if (!open) return
    var result by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(api) { result = api.diagnoseCatalog() }
    AlertDialog({ open = false },containerColor = Panel,
        title = { Text("曲库诊断") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (result == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在读取当前账号可见的媒体信息…")
                } else {
                    Text(if (api.account.portalMusic) "仅检查音乐目录及曲目详情，不请求播放地址。" else "每个接口请求前 30 条，最多抽查 3 个音乐库。结果可能重复，不代表歌曲总数。",
                        fontSize = 13.sp,color = Soft)
                    SelectionContainer { Text(result.orEmpty(),fontSize = 14.sp) }
                    Text("视频也可能含音轨。没有 STRM 标记也可能是服务端未提供路径或容器。",
                        fontSize = 13.sp,color = Soft)
                }
            }
        },confirmButton = { PulseTextButton({ open = false }) { Text(if (result == null) "取消" else "关闭") } })
}
