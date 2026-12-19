package app.echobay.music

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Only extract a numeric playlist ID. Never request the pasted URL, its credentials or redirects.
internal data class PublicPlaylist(val netease: Boolean, val id: String) {
    val endpoint: String get() = if (netease)
        "https://music.163.com/api/playlist/detail?id=$id"
    else "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&format=json&onlysong=0&disstid=$id"

    companion object {
        private val link = Regex("""https?://[^\s<>]+""",RegexOption.IGNORE_CASE)
        fun parse(input: String): PublicPlaylist? {
            val text = input.trim()
            if (text.contains('\n') || text.contains('\r')) return null
            val raw = link.find(text)?.value ?: return null
            val url = raw.replace("/#/","/").toHttpUrlOrNull() ?: return null
            val netease = url.host in setOf("music.163.com","y.music.163.com","m.music.163.com")
            val qq = url.host in setOf("y.qq.com","i.y.qq.com","m.y.qq.com")
            if (!netease && !qq) return null
            if (url.pathSegments.none { it == "playlist" || it == "taoge" || it == "diss" || it == "playlist.html" }) return null
            val id = (url.queryParameter("disstid") ?: url.queryParameter("id") ?:
                url.pathSegments.last().substringBefore('.')).takeWhile(Char::isDigit)
            if (!id.matches(Regex("[0-9]{1,20}"))) return null
            return PublicPlaylist(netease,id)
        }
    }

    fun decode(json: JSONObject): List<ImportRow> {
        val list = if (netease) json.optJSONObject("result") ?: json.optJSONObject("playlist")
            else json.optJSONArray("cdlist")?.optJSONObject(0)
        if (list == null) throw InputError("歌单不存在或需要登录，请改用导出文件")
        val tracks = list.optJSONArray(if (netease) "tracks" else "songlist")
        if (tracks == null || tracks.length() == 0) throw InputError("平台未公开曲目，请改用导出文件")
        val total = list.optInt(if (netease) "trackCount" else "songnum")
        requireInput(total <= tracks.length()) { "平台只返回了 " + tracks.length() + " / $total 首，请改用完整导出文件" }
        return List(tracks.length()) { index ->
            val song = tracks.optJSONObject(index) ?: JSONObject()
            val artists = song.optJSONArray("artists") ?: song.optJSONArray("ar") ?: song.optJSONArray("singer")
            val performer = (0 until (artists?.length() ?: 0)).mapNotNull {
                artists?.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank)
            }.joinToString(" / ")
            val album = song.optJSONObject("album") ?: song.optJSONObject("al")
            ImportRow(song.optString("songname").ifBlank { song.optString("name") },performer,
                album?.optString("name") ?: song.optString("albumname"),
                if (netease) song.optLong("dt",song.optLong("duration")) else song.optLong("interval") * 1000)
        }
    }

    suspend fun read(): List<ImportRow> = withContext(Dispatchers.IO) {
        val client = Network.base.newBuilder().callTimeout(15,TimeUnit.SECONDS).build()
        val request = Request.Builder().url(endpoint).header("Accept","application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiFailure(response.code,"无法读取公开歌单，请使用导出文件")
            val body = response.body ?: throw InputError("未返回歌单")
            requireInput(!body.source().request(8_388_609)) { "歌单响应过大，请分批导入" }
            val json = try { JSONObject(body.string()) }
            catch (_: org.json.JSONException) { throw InputError("平台未返回公开歌单，请使用导出文件") }
            decode(json)
        }
    }
}
