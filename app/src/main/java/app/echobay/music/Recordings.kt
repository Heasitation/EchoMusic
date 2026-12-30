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
                       val bytes: Long = 0, val atmos: Boolean = false) {
    fun pack() = JSONArray(listOf(codec,bitrate,depth,rate,channels,recording,isrc,estimated,bytes,atmos))
    companion object {
        fun unpack(a: JSONArray?) = if (a == null) TrackSignal() else TrackSignal(a.optString(0),a.optInt(1),
            a.optInt(2),a.optInt(3),a.optInt(4),a.optString(5),a.optString(6),a.optBoolean(7),a.optLong(8,0).coerceAtLeast(0),a.optBoolean(9))

        fun from(item: JSONObject): TrackSignal {
            val source = item.audioSource()
            val index = source?.optInt("DefaultAudioStreamIndex",-1) ?: -1
            fun stream(row: JSONObject?): JSONObject? {
                val tracks = row?.optJSONArray("MediaStreams") ?: return null
                val audio = (0 until tracks.length()).mapNotNull { tracks.optJSONObject(it) }
                    .filter { it.optString("Type").equals("Audio",true) }
                return audio.firstOrNull { index >= 0 && it.optInt("Index",-1) == index }
                    ?: audio.firstOrNull { it.optBoolean("IsDefault") } ?: audio.firstOrNull()
            }
            val primary = stream(source)
            val other = stream(item)?.takeIf {
                primary == null || (primary.optInt("Index",-1) == it.optInt("Index",-1) &&
                    (primary.isNull("Codec") || it.isNull("Codec") ||
                        primary.optString("Codec").equals(it.optString("Codec"),true)))
            }
            fun number(vararg fields: String): Int {
                for (row in arrayOf(primary,other,source,item)) {
                    if (row != null) for (key in fields) row.optInt(key).takeIf { it > 0 }?.let { return it }
                }
                return 0
            }
            val ids = item.optJSONObject("ProviderIds")
            fun id(key: String) = (ids?.opt(key) as? String)?.trim()?.uppercase().orEmpty()
            val codec = (primary?.opt("Codec") as? String)?.takeIf { it.isNotBlank() }
                ?: other?.opt("Codec") as? String
            return TrackSignal(codec.orEmpty().trim().uppercase(),number("BitRate","Bitrate"),
                number("BitDepth","BitsPerSample"),number("SampleRate","SamplingRate"),number("Channels"),
                id("MusicBrainzTrack").ifEmpty { id("MusicBrainzRecording") },
                id("ISRC").ifEmpty { id("Isrc") }.replace("-",""),bytes = item.audioBytes(),
                atmos = hasAtmos(codec, primary?.optString("Profile").orEmpty().ifBlank { other?.optString("Profile").orEmpty() }))
        }
    }
}

// File/container average, never the network transfer speed or a requested transcoding limit.
internal fun averageBits(bytes: Long, durationMs: Long): Int {
    if (bytes <= 0 || durationMs <= 0) return 0
    return (bytes.toDouble() * 8000.0 / durationMs).takeIf { it in 1000.0..Int.MAX_VALUE.toDouble() }?.toInt() ?: 0
}

internal fun TrackSignal.fillFrom(fallback: TrackSignal): TrackSignal {
    // Another encode of the same recording cannot supply this stream's
    // bit depth, sample rate, or other audio parameters.
    if (codec.isNotBlank() && fallback.codec.isNotBlank() && !codec.equals(fallback.codec,true)) return this
    return copy(
        codec = codec.ifBlank { fallback.codec },
        atmos = atmos || (fallback.atmos && (codec.isBlank() || codec.equals(fallback.codec,true))),
        depth = if (depth > 0) depth else fallback.depth,
        rate = if (rate > 0) rate else fallback.rate,
        channels = if (channels > 0) channels else fallback.channels,
        bitrate = if (bitrate > 0) bitrate else fallback.bitrate,
        estimated = if (bitrate > 0) estimated else fallback.estimated,
        bytes = if (bytes > 0) bytes else fallback.bytes
    )
}

private val Entry.encoding get() = signal.codec.ifBlank { format }.uppercase()
private val losslessFormats = setOf("FLAC","ALAC","APE","WAVPACK","WV","TAK","TTA")
private val Entry.lossless get() = encoding in losslessFormats || encoding.startsWith("PCM")
internal fun Entry.audioLabel() = buildList {
    if (encoding.isNotBlank()) add(encoding)
    signal.grade?.let { add(it.description) }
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
