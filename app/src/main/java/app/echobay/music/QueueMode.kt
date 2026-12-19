package app.echobay.music

import androidx.media3.common.Player

internal enum class QueueMode(val title: String, val repeat: Int, val shuffle: Boolean = false) {
    ORDER("顺序播放", Player.REPEAT_MODE_OFF),
    LOOP("列表循环", Player.REPEAT_MODE_ALL),
    ONE("单曲循环", Player.REPEAT_MODE_ONE),
    RANDOM("随机播放", Player.REPEAT_MODE_OFF, true);

    companion object {
        fun current(shuffled: Boolean, repeat: Int) = when {
            repeat == Player.REPEAT_MODE_ONE -> ONE
            shuffled -> RANDOM
            repeat == Player.REPEAT_MODE_ALL -> LOOP
            else -> ORDER
        }
    }
}

// Set both flags without restarting playback or replacing the current queue.
internal fun Player.useMode(mode: QueueMode) {
    if (repeatMode != mode.repeat) repeatMode = mode.repeat
    if (shuffleModeEnabled != mode.shuffle) shuffleModeEnabled = mode.shuffle
}
