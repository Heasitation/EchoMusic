package app.echobay.music

internal const val AUTO_QUALITY = 0
internal const val DIRECT_QUALITY = -1

// Positive values are the target audio bitrate passed to Emby, in bits per second.
internal val aacRates = linkedMapOf(
    320000 to "超高", 256000 to "高品质", 192000 to "均衡", 128000 to "标准", 64000 to "省流"
)

internal fun Account.playbackQuality(requested: Int) = when {
    requested == DIRECT_QUALITY -> DIRECT_QUALITY
    canTranscodeAudio && requested in aacRates -> requested
    else -> AUTO_QUALITY
}

internal fun directLabel(song: Entry?, info: SongInfo?): String {
    val codec = info?.let { TrackSignal.from(it.item).codec }.orEmpty()
        .ifBlank { song?.signal?.codec.orEmpty() }.ifBlank { song?.format.orEmpty() }.uppercase()
    val lossless = codec in setOf("FLAC","ALAC") || codec.startsWith("PCM_") || codec == "PCM"
    return if (lossless) "无损直放 · $codec" else "原文件直放"
}
