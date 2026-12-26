package app.echobay.music

// Source specifications only. Never infer bit depth from bitrate, a file extension,
// a decoded output format, or the sample rate requested from Android.
internal enum class AudioGrade(val badge: String, val description: String) {
    LOSSLESS("无损", "无损编码"),
    CD("CD", "CD 规格 · 无损"),
    HIFI("Hi-Fi", "Hi-Fi · 无损"),
    HI_RES("Hi-Res", "Hi-Res · 高解析无损"),
    ATMOS("Atmos", "Dolby Atmos · 全景声音轨")
}

internal fun hasAtmos(codec: String?, profile: String = ""): Boolean {
    val name = codec.orEmpty().uppercase().replace("-", "").replace("_", "").replace(" ", "")
    return name == "EAC3JOC" || name == "EC+3" ||
        (profile.isNotBlank() && name in setOf("EAC3", "EC3", "TRUEHD", "MLP") &&
            profile.trim().uppercase() in setOf("JOC", "ATMOS", "DOLBY ATMOS",
                "DOLBY DIGITAL PLUS + DOLBY ATMOS", "DOLBY TRUEHD + DOLBY ATMOS"))
}

private val qualityCodecs = setOf("FLAC", "ALAC", "APE", "TAK", "TTA", "PCM")
private val linearPcm = Regex("PCM_[SUF](8|16|24|32|64)(LE|BE)?")

internal val TrackSignal.grade: AudioGrade? get() {
    if (atmos || hasAtmos(codec)) return AudioGrade.ATMOS
    val name = codec.uppercase()
    if (name !in qualityCodecs && !linearPcm.matches(name)) return null
    return when {
        depth in 24..64 && rate in 88200..768000 -> AudioGrade.HI_RES
        depth == 16 && rate == 44100 && channels == 2 -> AudioGrade.CD
        depth in 16..64 && rate in 44100..768000 -> AudioGrade.HIFI
        else -> AudioGrade.LOSSLESS
    }
}
