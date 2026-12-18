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
        Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回我的唱片",Accent) { back() }
        Line("设置",22,bold = true)
    }
    ThemePicker(model)
    OutputPreferences(model)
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

@Composable internal fun OutputPreferences(model: MusicModel) {
    var expanded by remember { mutableStateOf(false) }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp,vertical = 15.dp),color = White.copy(.1f))
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)
        .glass(RoundedCornerShape(20.dp),White.copy(.035f))) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(15.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.GraphicEq,null,tint = Accent)
            Line("输出引擎",16,bold = true,modifier = Modifier.weight(1f))
            if (!expanded) Line(model.engine.title,14,Accent)
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null,tint = Soft)
        }
        androidx.compose.animation.AnimatedVisibility(expanded) {
            Column(Modifier.padding(start = 8.dp,end = 8.dp,bottom = 12.dp)) {
                Engine.entries.forEach { engine ->
                    val current = model.engine == engine
                    Row(Modifier.fillMaxWidth().background(if (current) Accent.copy(.12f) else androidx.compose.ui.graphics.Color.Transparent,
                        RoundedCornerShape(14.dp)).clickable { if (!current) model.selectEngine(engine) }.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(if (current) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                            if (current) "已选择" else null,Modifier.size(21.dp),tint = if (current) Accent else Soft)
                        Column {
                            Line(engine.title,16,if (current) Accent else White,true)
                            Text(engine.hint,color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
                        }
                    }
                }
                Text("切换会短暂停播。原生引擎支持 16 位单声道和双声道 PCM。无法使用时自动回退，在播放队列的「输出参数」查看实际引擎。",
                    Modifier.padding(start = 10.dp,end = 10.dp,top = 8.dp),color = Soft,fontSize = 12.sp,lineHeight = 18.sp)
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    ToggleSetting("蓝牙车机歌词","蓝牙播放时用当前歌词替换系统媒体标题，锁屏和通知也会显示。需要车机支持动态更新歌名。",model.carLyrics,model::showCarLyrics)
}
