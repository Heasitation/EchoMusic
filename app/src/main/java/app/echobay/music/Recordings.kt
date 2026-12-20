package app.echobay.music

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs

internal fun JSONObject.audioSource(): JSONObject? {
    val sources = optJSONArray("MediaSources") ?: return null
    val id = optString("Id")
    if (id.isNotBlank()) for (index in 0 until sources.length()) {
        val source = sources.optJSONObject(index) ?: continue
        if (source.optString("Id") == id) return source
    }
    return sources.optJSONObject(0)
}

internal fun JSONObject.audioBytes(): Long {
    val source = audioSource()
    if (strm() || source?.strm() == true) return 0
    return source?.optLong("Size")?.takeIf { it > 0 } ?: optLong("Size").coerceAtLeast(0)
}

internal fun fileSize(bytes: Long): String {
    if (bytes <= 0) return ""
    if (bytes < 1000) return "$bytes B"
    val (unit,base) = when {
        bytes >= 1_000_000_000 -> "GB" to 1e9
        bytes >= 1_000_000 -> "MB" to 1e6
        else -> "KB" to 1e3
    }
    return "%.2f %s".format(java.util.Locale.ROOT,bytes / base,unit)
}

data class TrackSignal(val codec: String = "", val bitrate: Int = 0, val depth: Int = 0, val rate: Int = 0,
                       val channels: Int = 0, val recording: String = "", val isrc: String = "", val estimated: Boolean = false,
                       val bytes: Long = 0) {
    fun pack() = JSONArray(listOf(codec,bitrate,depth,rate,channels,recording,isrc,estimated,bytes))
    companion object {
        fun unpack(a: JSONArray?) = if (a == null) TrackSignal() else TrackSignal(a.optString(0),a.optInt(1),
            a.optInt(2),a.optInt(3),a.optInt(4),a.optString(5),a.optString(6),a.optBoolean(7),a.optLong(8,0).coerceAtLeast(0))

        fun from(item: JSONObject): TrackSignal {
            val source = item.audioSource()
            val streams = item.optJSONArray("MediaStreams") ?: source?.optJSONArray("MediaStreams")
            val audio = (0 until (streams?.length() ?: 0)).mapNotNull { streams?.optJSONObject(it) }
                .firstOrNull { it.optString("Type").equals("Audio",true) }
            val ids = item.optJSONObject("ProviderIds")
            fun id(key: String) = (ids?.opt(key) as? String)?.trim()?.uppercase().orEmpty()
            return TrackSignal((audio?.opt("Codec") as? String).orEmpty().uppercase(),
                audio?.optInt("BitRate")?.takeIf { it > 0 } ?: item.optInt("Bitrate").takeIf { it > 0 }
                    ?: item.optInt("BitRate").takeIf { it > 0 } ?: source?.optInt("Bitrate") ?: 0,
                audio?.optInt("BitDepth") ?: 0, audio?.optInt("SampleRate") ?: 0, audio?.optInt("Channels") ?: 0,
                id("MusicBrainzTrack").ifEmpty { id("MusicBrainzRecording") },
                id("ISRC").ifEmpty { id("Isrc") }.replace("-",""),bytes = item.audioBytes())
        }
    }
}

private val Entry.encoding get() = signal.codec.ifBlank { format }.uppercase()
private val losslessFormats = setOf("FLAC","ALAC","APE","WAVPACK","WV","TAK","TTA")
private val Entry.lossless get() = encoding in losslessFormats || encoding.startsWith("PCM")
internal fun Entry.audioLabel() = buildList {
    if (encoding.isNotBlank()) add(encoding)
    if (lossless) add("无损")
    if (signal.depth > 0) add(signal.depth.toString() + " bit")
    if (signal.rate > 0) add((signal.rate / 1000.0).toString().removeSuffix(".0") + " kHz")
    if (signal.bitrate > 0) add((if (signal.estimated) "约 " else "") + (signal.bitrate / 1000) + " kbps")
}.joinToString(" · ").ifBlank { "音质未知" }

// Source quality is separate from the listener's streaming/transcoding limit.
private val signalOrder = compareByDescending<Entry> { it.lossless }
    .thenByDescending { if (it.lossless) it.signal.depth else 0 }
    .thenByDescending { if (it.lossless) it.signal.rate else it.signal.bitrate / (it.signal.channels.takeIf { c -> c > 0 } ?: 2) }

private val separators = Regex("""[\p{Z}\p{P}\s]+""")
private val qualityTag = Regex("""(?i)\s*[(\[]\s*(?:flac|hi-res|无损|(?:128|192|256|320)\s*kbps)\s*[)\]]$""")
private val versionTag = Regex("""(?i)\b(live|remix|remastered?|acoustic|instrumental|demo)\b|现场|伴奏|重制|混音|翻唱""")
private fun norm(value: String) = Normalizer.normalize(value,Normalizer.Form.NFKC).lowercase().replace(separators,"")
private fun Entry.recordKey(): Pair<String,String> {
    val song = norm(Normalizer.normalize(title,Normalizer.Form.NFKC).replace(qualityTag,""))
    val artistKey = norm(artist)
    return if (artistKey in setOf("","未知艺人","未知歌手","unknown","unknownartist") || song.isEmpty() || song == "未命名")
        "" to id else artistKey to song
}

private fun compatible(a: Entry, b: Entry): Boolean {
    if (a.id.substringBefore(':') == b.id.substringBefore(':')) return false
    val x = a.signal
    val y = b.signal
    val mb = x.recording.isNotEmpty() && y.recording.isNotEmpty()
    val isrc = x.isrc.isNotEmpty() && y.isrc.isNotEmpty()
    if ((mb && x.recording != y.recording) || (isrc && x.isrc != y.isrc)) return false
    if (a.duration <= 0 || b.duration <= 0) return mb || isrc
    val diff = abs(a.duration - b.duration)
    if (diff > 5000) return false
    val albumA = norm(a.album)
    val albumB = norm(b.album)
    if (albumA != albumB && (versionTag.containsMatchIn(a.album) || versionTag.containsMatchIn(b.album))) return false
    return mb || isrc || if (albumA.isNotBlank() && albumB.isNotBlank()) albumA == albumB && diff <= 3000 else diff <= 1000
}

internal data class Recordings(val songs: List<Entry>, val variants: Map<String,List<Entry>>) {
    fun versions(song: Entry) = variants[song.id] ?: listOf(song)
}

// Keep the first occurrence's position and every playable source. Never collapse two items from one library.
internal fun recordings(rows: List<Entry>): Recordings {
    val buckets = HashMap<Pair<String,String>, MutableList<MutableList<Entry>>>()
    val order = mutableListOf<MutableList<Entry>>()
    for (row in rows.distinctBy { it.id }) {
        val groups = buckets.getOrPut(row.recordKey()) { mutableListOf() }
        val existing = groups.firstOrNull { group -> group.all { compatible(it,row) } }
        if (existing != null) existing.add(row)
        else mutableListOf(row).also { order.add(it); groups.add(it) }
    }
    val variants = mutableMapOf<String,List<Entry>>()
    val songs = order.map { group ->
        if (group.size > 1) {
            group.sortWith(signalOrder)
            variants[group.first().id] = group
        }
        group.first()
    }
    return Recordings(songs,variants)
}
