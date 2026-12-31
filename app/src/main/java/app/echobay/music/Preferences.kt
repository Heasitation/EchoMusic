package app.echobay.music

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable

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

@Composable internal fun Preferences(model: MusicModel, backLabel: String = "返回我的唱片", back: () -> Unit) {
    val config by model.buffer.settings.collectAsState()
    val status by model.buffer.state.collectAsState()
    VisiblePolling(model.buffer) { while (true) { model.buffer.measure(); kotlinx.coroutines.delay(4000) } }
    Row(Modifier.fillMaxWidth().padding(start = 4.dp,bottom = 10.dp),verticalAlignment = Alignment.CenterVertically) {
        Glyph(Icons.AutoMirrored.Rounded.ArrowBack,backLabel,Accent) { back() }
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
        if (config.mb != 0) Text("缓冲充足后仅预取下一首前 ${config.prefixBytes(false)/1024} KiB，计费网络最多 128 KiB。",
            color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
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
        PulseTextButton({
            model.buffer.clear(model.player?.currentMediaItem?.mediaMetadata?.extras?.getString("session"))
        }) { Text("清空预缓存") }
    }
    HorizontalDivider(Modifier.padding(18.dp),color = White.copy(.1f))
    ToggleSetting("左右滑动切歌","在迷你播放器的封面和歌名区域，或播放页的封面、歌名和歌手上左滑下一首，右滑上一首。",model.swipeTracks,model::enableSwipe)
    ToggleSetting("在线歌词","缺少同步歌词时用歌名、艺人、专辑和时长查询 LRCLIB。未命中会继续搜索，可在播放页的更多菜单中重试。",model.onlineLyrics, model::allowOnline)
    DesktopLyricSettings()
    val metrics by model.getApplication<TideApp>().diagnostics.summary.collectAsState()
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp,vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Line("本次运行 · 播放诊断",17,bold = true)
        val recovery = if (metrics.errors == 0) "暂无错误" else
            "错误 ${metrics.errors} 次 · 恢复 ${metrics.recovered * 100 / metrics.errors}% · 最近 P${metrics.lastCode}"
        Text(listOf(metrics.latency("起播",metrics.starts),metrics.latency("切歌",metrics.switches),
            "播放卡顿　${metrics.stalls} 次 · 已累计 ${metrics.stalledMs} ms",recovery).joinToString("\n"),
            color = White,fontSize = 13.sp,lineHeight = 21.sp)
        Text("仅本机内存统计。耗时截至播放器进入播放状态，满 20 次后显示最近最多 100 次的 P95。卡顿时长在结束后计入。",
            color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
    }
    if (model.supportsQuality()) {
        HorizontalDivider(Modifier.padding(18.dp),color = White.copy(.1f))
        Line("播放音质",17,bold = true,modifier = Modifier.padding(horizontal = 20.dp))
        QualityOptions(model) {}
    }
    HorizontalDivider(Modifier.padding(18.dp),color = White.copy(.1f))
    AboutMusic()
}

internal fun openRepository(launch: (Intent) -> Unit): Boolean = try {
    launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Heasitation/EchoMusic")))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

@Composable private fun AboutMusic() {
    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    SheetAction("关于潮音", Icons.Rounded.Info) { show = true }
    if (!show) return
    val context = LocalContext.current
    val version = remember(context) {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName?.takeIf { it.isNotBlank() }
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
    }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { show = false }, containerColor = Panel,
        title = { Text("潮音", color = White) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(version?.let { "当前版本 $it" } ?: "版本未知", color = Soft)
                Text("GitHub · Heasitation/EchoMusic", color = Accent, modifier = Modifier
                    .fillMaxWidth().clickable(role = Role.Button, onClickLabel = "打开 GitHub 仓库") {
                        failed = !openRepository { context.startActivity(it) }
                    }.padding(vertical = 16.dp))
                if (failed) Text("无法打开链接，请检查浏览器或系统限制。", color = Soft)
            }
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } })
}


internal fun capacityLabel(mb: Int): String = when {
    mb < 0 -> "自动"
    mb == 0 -> "关闭"
    mb >= 1024 -> "${mb / 1024} GB"
    else -> "$mb MB"
}

@Composable internal fun OutputPreferences(model: MusicModel) {
    var expanded by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    if (advanced) Dialog({ advanced = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(14.dp).widthIn(max = 460.dp).fillMaxWidth().fillMaxHeight(.92f),
            color = Panel, shape = RoundedCornerShape(27.dp)) {
            OutputSettings(model) { advanced = false }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp,vertical = 15.dp),color = White.copy(.1f))
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)
        .glass(RoundedCornerShape(20.dp),White.copy(.035f))) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(15.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.GraphicEq,null,tint = Accent)
            Line("输出引擎",16,bold = true,modifier = Modifier.weight(1f))
            if (!expanded) Line(model.engine.title,14,Accent)
            Icon(Icons.Rounded.ExpandMore,null,Modifier.disclosure(expanded),tint = Soft)
        }
        androidx.compose.animation.AnimatedVisibility(expanded) {
            Column(Modifier.activeLayer(expanded).padding(start = 8.dp,end = 8.dp,bottom = 12.dp)) {
                Text("通用配置 · 已单独设置的设备优先使用自己的引擎",Modifier.padding(10.dp),
                    color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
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
        HorizontalDivider(Modifier.padding(horizontal = 16.dp),color = White.copy(.08f))
        Row(Modifier.fillMaxWidth().clickable { advanced = true }.padding(horizontal = 15.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.Tune,null,tint = Accent)
            Line("分设备音频设置",15,modifier = Modifier.weight(1f))
            val active by model.outputRoute.collectAsState()
            if (active != OutputRoute.GENERAL) Line(active.title,13,Soft)
            Icon(Icons.Rounded.ChevronRight,null,tint = Soft)
        }
    }
    Spacer(Modifier.height(8.dp))
    ToggleSetting("蓝牙车机歌词","蓝牙播放时用当前歌词替换系统媒体标题，锁屏和通知也会显示。需要车机支持动态更新歌名。",model.carLyrics,model::showCarLyrics)
}

@Composable internal fun OutputSettings(model: MusicModel, close: () -> Unit) {
    val active by model.outputRoute.collectAsState()
    var route by remember { mutableStateOf(active) }
    val profile = remember(route,model.configRevision) { model.outputs.resolve(route) }
    val custom = model.outputs.independent(route)
    val scroll = rememberScrollState()
    val compact = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 620
    Column(Modifier.fillMaxSize().padding(horizontal = 17.dp)
        .then(if (compact) Modifier.verticalScroll(scroll) else Modifier)) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp),verticalAlignment = Alignment.CenterVertically) {
            Line("音频输出",21,bold = true,modifier = Modifier.weight(1f))
            Glyph(Icons.Rounded.Close,"关闭音频设置",Soft) { close() }
        }
        Text(if (active == OutputRoute.GENERAL) "当前使用通用配置，播放时自动识别设备"
             else "当前设备 · ${active.title}　配置 · ${model.outputs.resolve(active).engine.title}",
             color = Accent,fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
        OutputRoute.entries.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { option ->
                    val selected = route == option
                    val icon = when (option) {
                        OutputRoute.GENERAL -> Icons.Rounded.Tune
                        OutputRoute.SPEAKER -> Icons.Rounded.Speaker
                        OutputRoute.WIRED -> Icons.Rounded.Headphones
                        OutputRoute.BLUETOOTH -> Icons.Rounded.Bluetooth
                        OutputRoute.USB -> Icons.Rounded.Usb
                        OutputRoute.HDMI -> Icons.Rounded.SettingsInputHdmi
                    }
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                        .background(if (selected) Accent.copy(.18f) else White.copy(.045f))
                        .selectable(selected,role = Role.Tab) { route = option }
                        .padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icon,null,Modifier.size(21.dp),tint = if (selected) Accent else Soft)
                        Spacer(Modifier.height(3.dp))
                        Line(option.title,13,if (selected) Accent else White,selected)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Line(when {
                route == OutputRoute.GENERAL -> "默认配置"
                custom -> "独立配置"
                else -> "跟随通用 · 修改后独立保存"
            },12,Soft,modifier = Modifier.weight(1f))
            PulseTextButton({ model.updateOutput(route,null) },enabled = custom) {
                Text(if (route == OutputRoute.GENERAL) "恢复默认" else "跟随通用",fontSize = 13.sp)
            }
        }
        HorizontalDivider(color = White.copy(.09f))
        LaunchedEffect(route) { if (!compact) scroll.scrollTo(0) }
        Column(Modifier.then(if (compact) Modifier else Modifier.weight(1f).verticalScroll(scroll)).padding(vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            var menu by remember(route) { mutableStateOf(false) }
            Box {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(White.copy(.055f))
                    .clickable { menu = true }.padding(13.dp),verticalAlignment = Alignment.CenterVertically) {
                    Line("输出引擎",15,bold = true,modifier = Modifier.weight(1f))
                    Line(profile.engine.title,15,Accent,true)
                    Icon(Icons.Rounded.ExpandMore,null,tint = Accent)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false },containerColor = Panel) {
                    Engine.entries.forEach { engine ->
                        DropdownMenuItem(text = { Line(engine.title,15,if (engine == profile.engine) Accent else White) },onClick = {
                            if (engine != profile.engine) {
                                val stored = model.outputs.read(route,engine)
                                model.updateOutput(route,stored.copy(levelDb = profile.levelDb))
                            }
                            menu = false
                        })
                    }
                }
            }
            if (profile.engine == Engine.TRACK) {
                AudioChoices("采样率 · kHz", trackRates,profile.rateHz,
                    { when (it) { 0 -> "随源"; 44100 -> "44.1"; else -> (it/1000).toString() } },
                    "固定采样率会对不同频率的 PCM 进行重采样，不会增加原曲细节。") {
                        model.updateOutput(route,profile.copy(rateHz = it))
                    }
            }
            if (profile.engine != Engine.DIRECT) {
                AudioChoices("输出缓冲 · ms",profile.engine.buffers(),profile.bufferMs,
                    { if (it == 0) "自动" else "$it" },
                    if (profile.engine.native) "原生队列自动值为 200 ms，设备还有额外缓冲。"
                    else "数值越小响应越快。遇到断音时调大，实际值受系统最低缓冲限制。") {
                        model.updateOutput(route,profile.copy(bufferMs = it))
                    }
            } else {
                Text("Direct 优先兼容的硬件卸载；不支持无缝播放时使用系统输出。采样率和缓冲由系统管理。",color = Soft,fontSize = 13.sp)
            }
            AudioChoices("音量衰减 · dB",levelsDb,profile.levelDb,{ if (it == 0) "关闭" else it.toString() },
                "只降低潮音的播放音量，系统媒体音量保持不变。") {
                    model.updateOutput(route,profile.copy(levelDb = it))
                }
            Text("修改自动保存。同类设备共用配置，调整当前引擎、采样率或缓冲时会短暂重新加载。上划播放页查看实际输出。",
                Modifier.padding(bottom = 14.dp),color = Soft,fontSize = 12.sp,lineHeight = 18.sp)
        }
    }
}

@Composable private fun AudioChoices(title: String, choices: List<Int>, value: Int, label: (Int) -> String,
                                     hint: String, change: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Line(title,15,bold = true)
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            choices.forEach { choice ->
                val selected = choice == value
                Box(Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(13.dp))
                    .background(if (selected) Accent.copy(.18f) else White.copy(.055f))
                    .selectable(selected,role = Role.RadioButton) { if (!selected) change(choice) },
                    contentAlignment = Alignment.Center) {
                    Line(label(choice),14,if (selected) Accent else White,selected)
                }
            }
        }
        Text(hint,color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
    }
}

@Composable private fun DesktopLyricSettings() {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as TideApp
    val prefs = app.prefs
    var media by remember { mutableStateOf(prefs.getBoolean(MEDIA_LYRICS,false)) }
    var allowed by remember { mutableStateOf(app.canOverlay()) }
    var requested by remember { mutableStateOf(prefs.getBoolean(OVERLAY_LYRICS,false)) }
    var enableAfterGrant by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    fun setFloating(checked: Boolean) {
        requested = checked
        prefs.edit().putBoolean(OVERLAY_LYRICS,checked).apply()
    }
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        allowed = app.canOverlay()
        if (allowed && enableAfterGrant) setFloating(true)
        enableAfterGrant = false
    }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
            if (key == OVERLAY_LYRICS) requested = prefs.getBoolean(OVERLAY_LYRICS,false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        allowed = app.canOverlay()
        onPauseOrDispose {}
    }
    ToggleSetting("通知栏歌词","在系统媒体卡片上显示当前歌词。锁屏和蓝牙设备也可能显示。",media) {
        media = it
        prefs.edit().putBoolean(MEDIA_LYRICS,it).apply()
    }
    val hint = if (allowed) "轻点显示控件，上下拖动调整位置。暂停或锁屏时隐藏。"
        else "需要悬浮窗权限。点开关前往授权，也可使用同步歌词小组件。"
    ToggleSetting("桌面悬浮歌词",hint,requested && allowed) {
        allowed = app.canOverlay()
        if (!it || allowed) setFloating(it)
        else {
            // Restoring permission can show an already enabled overlay before
            // the result arrives. Its close button must retain the last word.
            enableAfterGrant = !prefs.getBoolean(OVERLAY_LYRICS,false)
            val settings = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + app.packageName))
            if (runCatching { permission.launch(settings) }.isFailure) {
                enableAfterGrant = false
                android.widget.Toast.makeText(app,"请在系统设置中允许潮音显示在其他应用上层",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
