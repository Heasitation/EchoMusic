package app.echobay.music

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Inspect a requested MediaStore item. No file opens during library scans.
internal suspend fun readLocalSignal(context: Context, id: String): TrackSignal? = withContext(Dispatchers.IO) {
    if (id.toLongOrNull() == null) return@withContext null
    val uri = audioUri(id)
    val signal = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context,uri,null)
            val track = (0 until extractor.trackCount).asSequence().map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            fun number(key: String) = runCatching { track?.getInteger(key) }.getOrNull()?.coerceAtLeast(0) ?: 0
            val codec = codecName(track?.getString(MediaFormat.KEY_MIME)).orEmpty()
            val bits = number("bits-per-sample").takeIf { it > 0 }
                ?: if (codec == "PCM") pcmDepth(number(MediaFormat.KEY_PCM_ENCODING)) else null
            TrackSignal(codec = codec,
                bitrate = number(MediaFormat.KEY_BIT_RATE),rate = number(MediaFormat.KEY_SAMPLE_RATE),
                channels = number(MediaFormat.KEY_CHANNEL_COUNT),depth = bits ?: 0)
        } finally { extractor.release() }
    }.getOrNull()
    if (signal != null && signal.rate > 0 && signal.bitrate > 0 &&
        (Build.VERSION.SDK_INT < 31 || signal.depth > 0 || signal.codec in setOf("MP3","AAC","OPUS","VORBIS")))
        return@withContext signal
    val tags = runCatching {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(context,uri)
            fun read(key: Int) = reader.extractMetadata(key)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            TrackSignal(bitrate = read(MediaMetadataRetriever.METADATA_KEY_BITRATE),
                rate = if (Build.VERSION.SDK_INT >= 31) read(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE) else 0,
                depth = if (Build.VERSION.SDK_INT >= 31) read(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE) else 0)
        } finally { reader.release() }
    }.getOrNull()
    if (tags == null) signal else signal?.fillFrom(tags) ?: tags
}
