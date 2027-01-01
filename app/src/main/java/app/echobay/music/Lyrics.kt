package app.echobay.music

import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONArray
import kotlin.coroutines.resume
import java.util.concurrent.TimeUnit
import kotlin.math.*

data class LyricCue(val time: Long, val index: Int)
data class LyricLine(val start: Long, val text: String, val cues: List<LyricCue> = emptyList()) {
    // Enhanced LRC can contain repeated or out-of-order timestamps. Only
    // index long ordered lines, preserving the author's order in all cases.
    private val searchable = cues.size >= 16 && cues is RandomAccess &&
        (1 until cues.size).all { cues[it-1].time <= cues[it].time }

    private fun cueAt(at: Long): Int {
        if (!searchable) return cues.indexOfLast { it.time <= at }
        // Upper bound keeps the last cue when several share a timestamp.
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].time <= at) low = mid + 1 else high = mid
        }
        return low - 1
    }

    // A floating UTF-16 offset lets the renderer sweep across a timed syllable continuously.
    fun fill(at: Long, end: Long): Float {
        if (start < 0 || at < start) return 0f
        val i = cueAt(at)
        val from = cues.getOrNull(i)
        val to = cues.getOrNull(i + 1)
        val begin = from?.time ?: start
        val finish = to?.time ?: min(end,begin+7000)
        val first = from?.index ?: 0
        val t = ((at - begin).toFloat() / (finish - begin).coerceAtLeast(1)).coerceIn(0f, 1f)
        return first + t * ((to?.index ?: text.length) - first)
    }
}

data class Lyrics(val rows: List<LyricLine>, val source: String, val instrumental: Boolean = false, val credits: Map<String,String> = emptyMap()) {
    val timed = rows.firstOrNull()?.start?.let { it >= 0 } == true
    val mode = when {
        instrumental -> "纯音乐"
        !timed -> "纯文本"
        rows.any { it.cues.size >= 2 } -> "逐字时间轴"
        else -> "逐行时间轴"
    }
    fun active(at: Long): Int {
        if (!timed) return -1
        val i = rows.binarySearchBy(at) { it.start }
        return if (i >= 0) i else -i - 2
    }
}

object LyricParser {
    private val stamp = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val word = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val offset = Regex("""\[offset:([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    private val metadata = Regex("""^\[[a-zA-Z]+:.*]$""")
    private val sub = Regex("""(?m)^(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})\s*-->[^\n]*\n([^\n]+(?:\n(?!\d+\s*$)[^\n]+)*)""")
    private fun time(m: MatchResult): Long = m.groupValues[1].toLong() * 60000 +
        m.groupValues[2].toLong() * 1000 + m.groupValues[3].padEnd(3,'0').toLong()

    fun text(raw: String, source: String): Lyrics? {
        val clean = raw.removePrefix("\uFEFF").replace("\r", "").trim()
        if (clean.isBlank() || '\u0000' in clean || clean.startsWith("<html", true) || clean.startsWith("<!doctype", true)) return null
        if ("-->" in clean) {
            val lines = sub.findAll(clean).map {
                val (hour,min,sec,ms,body) = it.destructured
                LyricLine((hour.toLongOrNull() ?: 0) * 3600000 + min.toLong()*60000 + sec.toLong()*1000 + ms.toLong(),
                    body.replace(Regex("<[^>]*>"), "").trim())
            }.toList()
            if (lines.isNotEmpty()) return Lyrics(lines.sortedBy { it.start }, source)
        }
        val shift = offset.find(clean)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val rows = mutableListOf<LyricLine>()
        val plain = mutableListOf<LyricLine>()
        clean.lines().forEach { line ->
            val stamps = stamp.findAll(line).toList()
            if (stamps.isEmpty()) {
                if (line.isNotBlank() && !metadata.matches(line.trim())) plain.add(LyricLine(-1, line.trim()))
                return@forEach
            }
            val body = stamp.replace(line, "").trim()
            val cues = mutableListOf<LyricCue>()
            val builder = StringBuilder()
            var cursor = 0
            for (m in word.findAll(body)) {
                builder.append(body.substring(cursor, m.range.first))
                cues.add(LyricCue(time(m) - shift, builder.length))
                cursor = m.range.last + 1
            }
            builder.append(body.substring(cursor))
            if (builder.isNotBlank()) {
                for (m in stamps) {
                    val delta = time(m) - time(stamps.first())
                    rows += LyricLine((time(m) - shift).coerceAtLeast(0), builder.toString(),
                        cues.map { it.copy(time = (it.time + delta).coerceAtLeast(0)) })
                }
            }
        }
        val lines = if (rows.isEmpty()) plain else rows.sortedBy { it.start }.groupBy { it.start }.map { (_, pair) ->
            val base = pair.first()
            if (pair.size == 1) base else base.copy(text = pair.map { it.text }.distinct().joinToString("\n"))
        }
        val credits = mutableMapOf<String,String>()
        val tags = mapOf("au" to "词曲作者","by" to "歌词制作","作词" to "作词","作曲" to "作曲","编曲" to "编曲","词" to "作词","曲" to "作曲")
        (clean.lineSequence().take(20) + lines.asSequence().take(12).map { it.text }).forEach {
            val parts = it.trim().removeSurrounding("[","]").split('：',':',limit = 2)
            val role = tags[parts.first().trim().lowercase()]
            if (role != null && parts.size == 2 && parts.last().isNotBlank()) credits[role] = parts.last().trim()
        }
        return if (lines.isEmpty()) null else Lyrics(lines, source, credits = credits)
    }

    fun json(data: JSONObject, source: String): Lyrics? {
        if (data.optBoolean("instrumental")) return Lyrics(emptyList(), source, true)
        val rows = data.optJSONArray("Lyrics") ?: data.optJSONArray("lyrics")
        if (rows != null) {
            val lines = (0 until rows.length()).mapNotNull { index ->
                val r = rows.optJSONObject(index) ?: return@mapNotNull null
                val title = r.optString("Text", r.optString("text")).trim()
                val tick = if (r.isNull("Start")) r.optLong("start", -1) else r.optLong("Start", -1)
                if (title.isNotBlank()) LyricLine(if (tick < 0) -1 else tick / 10000, title) else null
            }
            if (lines.isNotEmpty()) return Lyrics(lines.sortedBy { it.start }, source)
        }
        for (field in listOf("syncedLyrics","Lyrics","lyrics","plainLyrics")) {
            val raw = data.opt(field) as? String ?: continue
            text(raw, source)?.let { return it }
        }
        return null
    }

    fun decode(raw: String, source: String): Lyrics? = when {
        raw.trimStart().startsWith("{") -> runCatching { json(JSONObject(raw), source) }.getOrNull()
        else -> text(raw, source)
    }
}

class LyricLibrary(private val http: OkHttpClient = Network.base,
                   private val onlineBase: HttpUrl = "https://lrclib.net/api/get".toHttpUrl()) {
    private val client = http.newBuilder().callTimeout(7, TimeUnit.SECONDS).build()

    @Volatile private var retryAfter = 0L

    private suspend fun read(request: Request,limit: Long = 512_000,
                             status: (Int) -> Unit = {}): String? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { continuation.resume(null) }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val result = try {
                    response.use {
                        status(it.code)
                        val body = it.body ?: return@use null
                        if (!it.isSuccessful || body.contentType()?.type in setOf("audio","video","image") ||
                            body.contentLength() > limit || body.source().request(limit+1)) return@use null
                        body.string()
                    }
                } catch (_: java.io.IOException) { null }
                continuation.resume(result)
            }
        })
    }

    suspend fun server(api: Emby, id: String, metadata: JSONObject? = null): Lyrics? {
        suspend fun fetch(path: String, p: Map<String, String> = emptyMap()) = read(Request.Builder().url(api.url(path, p))
            .apply { if (path.endsWith("/Lyrics")) header("Range", "bytes=0-511999") }
            .header("X-Emby-Token", api.account.token).header("Accept", "application/json,text/plain,text/vtt").build())
        val info = metadata ?: fetch("Users/${api.account.user}/Items/$id", mapOf("Fields" to "MediaSources,MediaStreams"))
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (info != null) {
            LyricParser.json(info, "音乐服")?.let { return it }
            val media = info.optJSONArray("MediaSources")?.optJSONObject(0)
            val streams = media?.optJSONArray("MediaStreams") ?: info.optJSONArray("MediaStreams")
            for (i in 0 until (streams?.length() ?: 0)) {
                val s = streams?.optJSONObject(i) ?: continue
                val codec = s.optString("Codec").lowercase()
                if (s.optString("Type") != "Subtitle" && codec != "lrc") continue
                val format = when (codec) { "lrc" -> "lrc"; "vtt","webvtt" -> "vtt"; else -> "srt" }
                val index = s.optInt("Index", -1)
                if (index < 0) continue
                val mediaId = media?.optString("Id")?.takeIf { it.isNotBlank() } ?: id
                val raw = fetch("Items/$id/$mediaId/Subtitles/$index/Stream.$format") ?: continue
                LyricParser.decode(raw, "音乐服")?.let { return it }
            }
        }
        // Optional Jellyfin-compatible extensions. Some Emby installations use the audio wildcard here.
        return fetch("Audio/$id/Lyrics")?.let { LyricParser.decode(it, "音乐服") }
    }

    suspend fun online(song: Entry): Lyrics? {
        if (System.currentTimeMillis() < retryAfter) return null
        val match = LyricMatch(song)
        var best: LyricCandidate? = null
        for ((index,url) in match.requests(onlineBase).withIndex()) {
            if (index > 0) delay(220)
            currentCoroutineContext().ensureActive()
            val exact = url.encodedPath == onlineBase.encodedPath
            var code = 0
            val request = Request.Builder().url(url).header("Accept","application/json")
                .header("User-Agent","EchoBay/0.7.6 (Android; app.echobay.music)").build()
            val raw = read(request,if (exact) 512_000 else 2_097_152) { code = it }
            if (code == 429) retryAfter = System.currentTimeMillis()+60_000
            if (raw == null) {
                if (code == 404 || code == 400 || code == 200) continue
                break
            }
            val records = runCatching {
                if (exact) listOf(JSONObject(raw)) else {
                    val rows = JSONArray(raw)
                    (0 until minOf(20,rows.length())).mapNotNull { rows.optJSONObject(it) }
                }
            }.getOrNull() ?: continue
            val candidate = records.mapNotNull { match.candidate(it,exact) }.maxByOrNull { it.score } ?: continue
            if (candidate.lyrics.timed || candidate.lyrics.instrumental) return candidate.lyrics
            if (candidate.score > (best?.score ?: -1)) best = candidate
        }
        return best?.lyrics
    }
}

data class Embedded(val owner: String, val song: String, val raw: String)

fun unsyncedId3(bytes: ByteArray): String? {
    if (bytes.size !in 5..512_000) return null
    val charset = when (bytes[0].toInt()) {
        0 -> Charsets.ISO_8859_1
        1 -> Charsets.UTF_16
        2 -> Charsets.UTF_16BE
        3 -> Charsets.UTF_8
        else -> return null
    }
    val width = if (bytes[0].toInt() in 1..2) 2 else 1
    var i = 4
    while (i + width <= bytes.size) {
        if (bytes[i].toInt() == 0 && (width == 1 || bytes[i+1].toInt() == 0)) {
            i += width
            return String(bytes, i, bytes.size-i, charset).trimEnd('\u0000')
        }
        i += width
    }
    return null
}
