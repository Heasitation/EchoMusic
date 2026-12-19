package app.echobay.music

import java.text.Normalizer
import kotlin.math.abs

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
    fun finish() { fields.add(value.toString().trim()); value.clear() }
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
    val header = text.substringBefore('\n')
    val separator = when {
        '\t' in header -> '\t'
        ';' in header && ',' !in header -> ';'
        else -> ','
    }
    val columns = cells(header,separator).first().map(::key)
    fun column(vararg names: String) = columns.indexOfFirst { it in names }
    val title = column("name","trackname","title","song","songname","track","歌曲名称","歌名","歌曲名","歌曲","名称","曲名")
    val artist = column("artist","artistname","artistnames","artists","trackartist","歌手","歌手名","艺人","表演者")
    val album = column("album","albumname","专辑","专辑名称")
    val millis = column("durationms","时长毫秒")
    val seconds = column("time","duration","时间","时长")
    val code = column("isrc")
    val hasColumns = title >= 0 && artist >= 0
    if (!hasColumns && separator == ',' && (split.containsMatchIn(header) || ',' !in header))
        return text.lineSequence().filter(String::isNotBlank).map { pair(it.trim(),artistFirst) }.toList()
    return cells(text,separator).drop(if (hasColumns) 1 else 0).map { row ->
        fun field(index: Int) = row.getOrNull(index).orEmpty()
        if (hasColumns) {
            val duration = field(millis).toLongOrNull() ?: field(seconds).toLongOrNull()?.times(1000) ?: 0
            ImportRow(field(title),field(artist),field(album),duration,field(code).uppercase().replace("-",""))
        } else if (artistFirst) ImportRow(field(1),field(0),field(2))
        else ImportRow(field(0),field(1),field(2))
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
