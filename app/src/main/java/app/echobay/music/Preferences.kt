package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*

@Composable private fun ToggleSetting(label: String, hint: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 21.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Line(label, 16, bold = true)
            if (hint.isNotEmpty()) Text(hint, color = Soft, fontSize = 12.sp, lineHeight = 17.sp)
        }
        Switch(checked, change)
    }
}

@Composable internal fun Preferences(model: MusicModel, back: () -> Unit) {
    val config by model.buffer.settings.collectAsState()
    val status by model.buffer.state.collectAsState()
    LaunchedEffect(Unit) { while (true) { model.buffer.measure(); kotlinx.coroutines.delay(4000) } }
    Row(Modifier.fillMaxWidth().padding(start = 4.dp,bottom = 10.dp),verticalAlignment = Alignment.CenterVertically) {
        Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回我的服务",Accent) { back() }
        Line("设置",22,bold = true)
    }
    ThemePicker(model)
    HorizontalDivider(Modifier.padding(20.dp),color = White.copy(.10f))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Line("待播预缓存",17,bold = true)
        Text(if (config.mb > 64) "使用本机存储，按需缓存，保留至少 512 MB 可用空间。"
             else "自动及 64 MB 以下使用运行内存，内存紧张时自动缩减。",
             color = Soft, fontSize = 12.sp, lineHeight = 17.sp)
        Spacer(Modifier.height(10.dp))
        listOf(listOf(0,-1,16,32,64),listOf(256,512,1024,2048,4096)).forEach { sizes ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                sizes.forEach { n ->
                    val active = config.mb == n
                    Box(Modifier.weight(1f).height(40.dp)
                        .glass(RoundedCornerShape(13.dp), if (active) Accent.copy(.24f) else White.copy(.025f))
                        .clickable { model.buffer.configure(config.copy(mb = n)) },contentAlignment = Alignment.Center) {
                        Line(capacityLabel(n),12, if (active) Accent else White,active)
                    }
                }
            }
        }
        if (status.spaceLimited) Text("存储空间不足，已暂停预取", color = Accent, fontSize = 12.sp)
    }
    if (config.mb != 0) ToggleSetting("仅 Wi-Fi 预缓存","关闭后将使用移动数据。",config.wifiOnly) {
        model.buffer.configure(config.copy(wifiOnly = it))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),verticalAlignment = Alignment.CenterVertically) {
        val used = if (status.bytes >= 1024 * MB) "%.2f GB".format(status.bytes / (1024.0 * MB))
            else "%.1f MB".format(status.bytes.toDouble() / MB)
        val limit = if (status.limitMb == 0) "0 MB" else capacityLabel(status.limitMb)
        Line("已用 $used / $limit",13, Soft, modifier = Modifier.weight(1f))
        TextButton({
            model.buffer.clear(model.player?.currentMediaItem?.mediaMetadata?.extras?.getString("session"))
        }) { Text("清空预缓存") }
    }
    HorizontalDivider(Modifier.padding(18.dp),color = White.copy(.1f))
    ToggleSetting("在线歌词","没有同步歌词时向 LRCLIB 查询歌名、艺人、专辑和时长。",model.onlineLyrics, model::allowOnline)
    HorizontalDivider(Modifier.padding(18.dp),color = White.copy(.1f))
    Line("播放音质",17,bold = true,modifier = Modifier.padding(horizontal = 20.dp))
    QualityOptions(model) {}
}


internal fun capacityLabel(mb: Int): String = when {
    mb < 0 -> "自动"
    mb == 0 -> "关闭"
    mb >= 1024 -> "${mb / 1024} GB"
    else -> "$mb MB"
}
