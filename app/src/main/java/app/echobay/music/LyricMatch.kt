package app.echobay.music

import okhttp3.HttpUrl
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val punctuation = Regex("[^\\p{L}\\p{N}]+")
private val artistSeparator = Regex("""(?i)\s*(?:[,，、;；&＆]|\s/\s|\s(?:feat\.?|ft\.?|featuring|with|x)\s)\s*""")
private val featuring = Regex("""(?i)(?:\s*[(（\[]\s*(?:feat\.?|ft\.?|featuring)\s+[^)）\]]+[)）\]]|\s+(?:feat\.?|ft\.?|featuring)\s+.+)$""")
private val decorator = Regex("""(?i)\s*[(（\[]\s*(?:official (?:music )?(?:video|audio)|lyrics?|歌词版|无损|hi-res|flac|\d{4} remaster(?:ed)?|remaster(?:ed)?(?: \d{4})?)\s*[)）\]]$""")
private val extension = Regex("""(?i)\.(?:flac|mp3|wav|m4a|ogg|aac|opus|ape|alac)$""")
private val filenameSplit = Regex("""\s+[-–—]\s+""")
private val unknown = setOf("unknown","unknownartist","未知","未知艺人","未知歌手","未知艺术家")
// Compare common Chinese script variants without rewriting displayed text.
@androidx.annotation.RequiresApi(29)
private object HanNames {
    private val simple by lazy { runCatching { android.icu.text.Transliterator.getInstance("Traditional-Simplified") }.getOrNull() }
    private val traditional by lazy { runCatching { android.icu.text.Transliterator.getInstance("Simplified-Traditional") }.getOrNull() }
    @Synchronized fun convert(text: String, alternate: Boolean): String {
        val simplified = simple?.transliterate(text) ?: text
        return if (alternate && simplified == text) traditional?.transliterate(text) ?: text else simplified
    }
}
private fun String.foldHan(alternate: Boolean = false) =
    if (android.os.Build.VERSION.SDK_INT >= 29 && any { it in '\u4e00'..'\u9fff' })
        HanNames.convert(this,alternate) else this
private fun String.key() = Normalizer.normalize(foldHan(),Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace(punctuation,"")
private fun String.core() = trim().replace(extension,"").replace(decorator,"").replace(featuring,"").trim()
private fun String.credit() = split(artistSeparator).map { it.trim() }.filter { it.isNotEmpty() }
private fun JSONObject.value(name: String) = (opt(name) as? String)?.trim().orEmpty()

internal data class LyricCandidate(val lyrics: Lyrics, val score: Int)

internal class LyricMatch(song: Entry) {
    private val title: String
    private val artists: List<String>
    private val album = song.album.trim().takeUnless { it.key() in unknown || it == "未知专辑" }.orEmpty()
    private val seconds = song.duration / 1000.0

    init {
        var name = song.title.trim().replace(extension,"")
        var by = song.artist.trim().takeUnless { it.key() in unknown }.orEmpty()
        val split = name.split(filenameSplit,limit = 2)
        if (split.size == 2 && split[0].isNotBlank() && split[1].isNotBlank()) {
            if (by.isBlank() && split[0].toIntOrNull() == null) by = split[0]
            if (split[0].key() == by.key() || split[0].toIntOrNull() != null) name = split[1]
        }
        title = name
        artists = by.credit()
    }

    fun requests(base: HttpUrl): List<HttpUrl> {
        if (title.core().key().isEmpty() || title == "未命名" || title.length > 300) return emptyList()
        val primary = artists.firstOrNull().orEmpty()
        if (primary.isBlank() && (album.isBlank() || seconds <= 0)) return emptyList()
        val search = base.resolve("search") ?: return emptyList()
        return buildList {
            if (primary.isNotBlank()) {
                val get = base.newBuilder().addQueryParameter("track_name",title).addQueryParameter("artist_name",primary)
                if (album.isNotBlank()) get.addQueryParameter("album_name",album)
                if (seconds.roundToInt() in 1..3600) get.addQueryParameter("duration",seconds.roundToInt().toString())
                add(get.build())
                add(search.newBuilder().addQueryParameter("track_name",title.core())
                    .addQueryParameter("artist_name",primary).build())
            }
            // Some providers index the artist as a combined credit. Verify it
            // locally rather than requiring the server to split it identically.
            add(search.newBuilder().addQueryParameter("track_name",title.core()).build())
            val alternate = title.core().foldHan(alternate = true)
            if (alternate != title.core()) add(search.newBuilder().addQueryParameter("track_name",alternate).build())
        }.distinct()
    }

    fun candidate(record: JSONObject, exact: Boolean): LyricCandidate? {
        val name = record.value("trackName").ifBlank { record.value("name") }
        val artist = record.value("artistName")
        if (!exact && (name.isBlank() || artist.isBlank())) return null
        // Keep edition qualifiers such as Live, cover, remix and instrumental.
        if (name.isNotBlank() && name.core().key() != title.core().key()) return null
        val credits = artist.credit().map { it.key() }
        if (artist.isNotBlank() && artists.isNotEmpty() && artists.first().key() !in credits) return null
        val albumMatch = album.isNotBlank() && album.key() == record.value("albumName").key()
        val duration = record.optDouble("duration",0.0)
        val delta = if (seconds > 0 && duration > 0 && duration.isFinite()) abs(seconds-duration) else null
        if (delta != null && delta > 8.0) return null
        if (artists.isEmpty() && (!albumMatch || delta == null || delta > 2.0)) return null
        if (!exact && !albumMatch && delta == null && name.key() != title.key()) return null
        val lyrics = LyricParser.json(record,"LRCLIB") ?: return null
        if (!exact && lyrics.instrumental) return null
        if (lyrics.timed && seconds > 0 && lyrics.rows.last().start > (seconds+8)*1000) return null
        var score = if (lyrics.timed) 100 else 0
        score += if (name.key() == title.key()) 10 else 0
        score += if (albumMatch) 14 else 0
        score += if (credits.firstOrNull() == artists.firstOrNull()?.key()) 6 else 0
        score += if (artists.size > 1 && artists.all { it.key() in credits }) 8 else 0
        score += if (delta != null) 25 - (3 * delta).roundToInt() else 0
        return LyricCandidate(lyrics,score)
    }
}
