package app.echobay.music

import java.text.Normalizer
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

internal data class ImportRow(val title: String, val artist: String, val album: String = "",
                              val duration: Long = 0, val isrc: String = "", val error: String? = null)
internal data class ImportMatch(val row: ImportRow, val songs: List<Entry> = emptyList(), val issue: String? = null)

private val punctuation = Regex("""[\p{Z}\p{P}\s]+""")
private val collaborators = Regex("""(?i)\s+(?:feat\.?|ft\.?|x)\s+|[、,，/&＆;；]""")
private fun key(text: String) = Normalizer.normalize(text,Normalizer.Form.NFKC).lowercase().replace(punctuation,"")
private fun artists(text: String) = text.split(collaborators).map(::key).filter(String::isNotEmpty).toSet()

// Parse quoted fields including escaped quotes and newlines, as in Spotify CSV exports.
private fun cells(text: String, separator: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var fields = mutableListOf<String>()
    val value = StringBuilder()
    var quoted = false
    var i = 0
    fun finish() {
        requireInput(fields.size < 256 && rows.size <= 10001) { "歌单过大，请分批导入" }
        fields.add(value.toString().trim())
        value.clear()
    }
    while (i < text.length) {
        val c = text[i++]
        when {
            c == '"' && quoted && text.getOrNull(i) == '"' -> { value.append(c); i++ }
            c == '"' && (quoted || value.isEmpty()) -> quoted = !quoted
            !quoted && c == separator -> finish()
            !quoted && c == '\n' -> {
                finish()
                if (fields.any { it.isNotEmpty() }) rows.add(fields)
                fields = mutableListOf()
            }
            else -> value.append(c)
        }
    }
    requireInput(!quoted) { "表格引号未闭合，请检查文件" }
    finish()
    if (fields.any { it.isNotEmpty() }) rows.add(fields)
    return rows
}

internal fun parsePlaylist(input: String, artistFirst: Boolean = false): List<ImportRow> {
    val text = input.removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n').trim()
    requireInput(text.isNotEmpty()) { "歌单为空" }
    val split = Regex("""\s+[-–—]\s+""")
    fun pair(line: String, reversed: Boolean): ImportRow {
        val parts = line.split(split,limit = 2)
        if (parts.size != 2) return ImportRow(line,"",error = "缺少歌名或歌手")
        return if (reversed) ImportRow(parts[1],parts[0]) else ImportRow(parts[0],parts[1])
    }
    if (text.startsWith("#EXTM3U",true) || text.startsWith("#EXTINF:",true)) {
        val rows = mutableListOf<ImportRow>()
        var pending = false
        for (line in text.lineSequence().map { it.trim() }) {
            if (line.startsWith("#EXTINF:",true)) {
                rows.add(pair(line.substringAfter(',',"").trim(),true))
                pending = true
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                if (!pending) rows.add(ImportRow("第 " + (rows.size + 1) + " 首","",error = "缺少 EXTINF 曲目信息"))
                pending = false
            }
        }
        return rows
    }
    if (text.startsWith("[playlist]",true)) {
        return text.lineSequence().filter { it.substringBefore('=').matches(Regex("(?i)title\\d+")) }
            .map { pair(it.substringAfter('=').trim(),true) }.toList()
    }
    if (text.startsWith("{") || text.startsWith("[")) return jsonPlaylist(text)
    val separators = listOf('\t',',',';','|','，','；')
    val declared = text.substringBefore('\n').takeIf { it.startsWith("sep=",true) && it.length == 5 }
        ?.last()?.takeIf { it in separators }
    val body = if (declared != null) text.substringAfter('\n',"") else text
    val first = body.substringBefore('\n')
    // Some exports put a playlist title and export date above the actual header.
    for (line in body.lineSequence().take(12)) {
        for (sep in declared?.let { listOf(it) } ?: separators) {
            if (sep !in line || line.length > 8192 || line.count { it == '"' } % 2 != 0) continue
            val columns = cells(line,sep).firstOrNull()?.map(::key) ?: continue
            fun column(vararg names: String) = columns.indexOfFirst { it in names }
            val title = column("name","trackname","title","song","songname","track","tracktitle","songtitle",
                "歌曲名称","歌名","歌曲名","歌曲","名称","曲名","歌曲标题","单曲名","单曲名称","音乐名称","音乐名","标题")
            val artist = column("artist","artistname","artistnames","artists","trackartist","singer","singername",
                "歌手","歌手名","歌手名称","艺人","艺人名","艺人名称","艺术家","表演者","演唱者","歌手艺人","作者")
            if (title < 0 || artist < 0) continue
            val album = column("album","albumname","专辑","专辑名称","专辑名","所属专辑")
            val millis = column("durationms","时长毫秒","时长ms","歌曲时长ms")
            val seconds = column("time","duration","durationsec","时间","时长","歌曲时长","时长秒","时长mmss","长度")
            val code = column("isrc")
            return cells(body.substring(body.indexOf(line)),sep).drop(1).map { row ->
                fun field(index: Int) = row.getOrNull(index).orEmpty()
                ImportRow(field(title),field(artist),field(album),
                    field(millis).toLongOrNull() ?: durationMillis(field(seconds)),field(code).uppercase().replace("-",""))
            }
        }
    }
    val separator = declared ?: separators.firstOrNull { it in first }
    if (separator == null || (declared == null && split.containsMatchIn(first) && separator != '\t'))
        return body.lineSequence().filter(String::isNotBlank).map { pair(it.trim(),artistFirst) }.toList()
    return cells(body,separator).map { row ->
        fun field(index: Int) = row.getOrNull(index).orEmpty()
        if (artistFirst) ImportRow(field(1),field(0),field(2))
        else ImportRow(field(0),field(1),field(2))
    }
}

private fun durationMillis(value: String): Long {
    val parts = value.split(':',limit = 4)
    if (parts.size > 3) return 0
    var seconds = 0.0
    for (part in parts) seconds = seconds * 60 + (part.toDoubleOrNull() ?: return 0)
    if (!seconds.isFinite() || seconds <= 0) return 0
    // Excel time cells store a fraction of one day.
    if (parts.size == 1 && seconds < 1) return (seconds * 86_400_000).toLong()
    return if (parts.size == 1 && seconds >= 10000) seconds.toLong() else (seconds * 1000).toLong()
}

private fun jsonPlaylist(text: String): List<ImportRow> {
    fun JSONObject.array(vararg keys: String) = keys.firstNotNullOfOrNull { optJSONArray(it) }
    fun JSONObject.field(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
        when (val value = opt(key)) {
            is JSONObject -> value.optString("name")
            is String, is Number -> value.toString()
            else -> null
        }?.trim()?.takeIf(String::isNotEmpty)
    }.orEmpty()
    val rows = try {
        if (text.startsWith("[")) JSONArray(text) else {
            val root = JSONObject(text)
            val list = root.optJSONObject("playlist") ?: root.optJSONObject("result") ?: root.optJSONObject("data")
                ?: root.optJSONArray("cdlist")?.optJSONObject(0) ?: root
            list.array("tracks","songs","list","songlist","songList","items","data")
        }
    } catch (_: org.json.JSONException) { null } ?: throw InputError("未识别 JSON 歌单，请选择包含歌曲列表的文件")
    requireInput(rows.length() <= 10000) { "单次最多匹配 10000 首，请分批导入" }
    return List(rows.length()) { i ->
        val row = rows.optJSONObject(i) ?: return@List ImportRow("第 ${i+1} 首","",error = "缺少歌曲信息")
        val song = row.optJSONObject("track") ?: row
        val artists = song.array("artists","ar","singer","artist")
        val names = (0 until (artists?.length() ?: 0)).mapNotNull { index ->
            val value = artists?.opt(index)
            if (value is JSONObject) value.field("name","title") else value as? String
        }.joinToString(" / ").ifBlank { song.field("artist","singer","artistName","singerName","歌手","歌手名称") }
        ImportRow(song.field("songname","songName","name","title","歌曲名称","歌名"),names,
            song.field("al","album","albumname","albumName","专辑"),
            song.field("duration_ms","durationMs","dt").toLongOrNull() ?: durationMillis(song.field("interval","duration")),
            song.field("isrc","ISRC").uppercase().replace("-",""))
    }
}

internal fun matchPlaylist(rows: List<ImportRow>, source: Emby, songs: List<Entry>,
                           versions: Map<String,List<Entry>>, existing: Set<String>): List<ImportMatch> {
    val byTitle = songs.filter { it.type == "Audio" }.groupBy { key(it.title) }
    val seen = existing.toMutableSet()
    return rows.map { row ->
        fun fail(message: String) = ImportMatch(row,issue = message)
        if (row.error != null) return@map fail(row.error)
        val singers = artists(row.artist)
        val title = key(row.title)
        if (title.isBlank() || singers.isEmpty()) return@map fail("缺少歌名或歌手")
        val matches = byTitle[title] ?: return@map fail("曲库中没有这首歌")
        val same = matches.filter { artists(it.artist) == singers }
        if (same.isEmpty()) return@map fail("同名歌曲的歌手不符")
        val compatible = same.filter {
            (row.isrc.isBlank() || it.signal.isrc.isBlank() || row.isrc == it.signal.isrc) &&
                (row.duration <= 0 || it.duration <= 0 || abs(row.duration - it.duration) <= 5000)
        }
        if (compatible.isEmpty()) return@map fail("时长或录音编号不符")
        val exact = compatible.filter { row.isrc.isNotBlank() && it.signal.isrc == row.isrc }
        val album = compatible.filter { row.album.isNotBlank() && key(row.album) == key(it.album) }
        val candidates = exact.ifEmpty { album.ifEmpty { compatible } }
        if (candidates.size != 1) return@map fail("存在多个版本，需手动选择")
        val item = candidates.single()
        val selected = (versions[item.id] ?: listOf(item)).map(source::forList)
        if (selected.any { it.id in existing }) return@map fail("已在歌单中")
        if (selected.any { it.id in seen }) return@map fail("重复曲目")
        seen.addAll(selected.map { it.id })
        ImportMatch(row,selected)
    }
}
