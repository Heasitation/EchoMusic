package app.echobay.music

internal const val AUTO_QUALITY = 0
internal const val DIRECT_QUALITY = -1

// Positive values are the target audio bitrate passed to Emby, in bits per second.
internal val aacRates = linkedMapOf(
    320000 to "超高", 256000 to "高品质", 192000 to "均衡", 128000 to "标准", 64000 to "省流"
)

internal fun Account.playbackQuality(requested: Int) = when {
    portalMusic -> AUTO_QUALITY
    requested == DIRECT_QUALITY -> DIRECT_QUALITY
    canTranscodeAudio && requested in aacRates -> requested
    else -> AUTO_QUALITY
}

internal fun directLabel(song: Entry?, info: SongInfo?): String {
    if (song != null && (info?.grade(song) ?: song.signal.grade) == AudioGrade.ATMOS)
        return "原文件直放 · Dolby Atmos"
    val codec = info?.let { TrackSignal.from(it.item).codec }.orEmpty()
        .ifBlank { song?.signal?.codec.orEmpty() }.ifBlank { song?.format.orEmpty() }.uppercase()
    val lossless = codec in setOf("FLAC","ALAC") || codec.startsWith("PCM_") || codec == "PCM"
    return if (lossless) "无损直放 · $codec" else "原文件直放"
}

// Only bypass the universal endpoint for supported containers. A STRM item's
// extension describes the pointer, not necessarily the format of its target.
private val originalContainers = setOf("FLAC","WAV","MP4","M4A","MKA","MKV","AC3","EC3","EAC3")
private val surroundCodecs = setOf("EAC3","AC3","TRUEHD","FLAC","ALAC")

internal fun Entry.preferOriginal(): Boolean {
    if (format.uppercase() !in originalContainers) return false
    val grade = signal.grade
    return grade == AudioGrade.ATMOS || grade == AudioGrade.HI_RES ||
        (grade == AudioGrade.HIFI && signal.depth >= 24) ||
        (signal.channels > 2 && signal.codec.uppercase() in surroundCodecs)
}
