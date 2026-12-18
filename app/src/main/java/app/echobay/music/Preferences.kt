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
        Line("待播内存缓存",17,bold = true)
        Text("按播放顺序预取，内存紧张时自动缩减。", color = Soft, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            listOf(0,-1,16,32,64).forEach { n ->
                val active = config.mb == n
                Box(Modifier.weight(1f).height(39.dp)
                    .glass(RoundedCornerShape(13.dp), if (active) Accent.copy(.24f) else White.copy(.025f))
                    .clickable { model.buffer.configure(config.copy(mb = n)) },contentAlignment = Alignment.Center) {
                    Line(when (n) { 0 -> "关闭"; -1 -> "自动"; else -> "$n MB" },12, if (active) Accent else White,active)
                }
            }
        }
    }
    if (config.mb != 0) ToggleSetting("仅 Wi-Fi 预缓存","关闭后将使用移动数据。",config.wifiOnly) {
        model.buffer.configure(config.copy(wifiOnly = it))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),verticalAlignment = Alignment.CenterVertically) {
        Line("已用 %.1f MB / ${status.limitMb} MB".format(status.bytes / 1048576.0),13, Soft, modifier = Modifier.weight(1f))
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
