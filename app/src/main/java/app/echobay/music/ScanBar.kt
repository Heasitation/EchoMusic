package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*

@Composable internal fun ScanBar(model: MusicModel, page: Collection) {
    val api = model.api ?: return
    var details by remember(api) { mutableStateOf(false) }
    val scanning = page.scanning
    val summary = when {
        scanning && page.stopped -> "正在停止扫描"
        scanning -> "扫描中 · 已读取 ${page.indexedCount} 首"
        page.error != null && page.scanMessage != null -> page.scanMessage.orEmpty()
        page.letters == null -> "当前显示 ${page.items.size} 首"
        api.sources.isNotEmpty() -> "合计 ${page.scannedSongs} 首 · 合并后 ${page.items.size} 首"
        else -> "共 ${page.items.size} 首"
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).glass(Round)
        .clickable(onClickLabel = "查看扫描详情") { details = true }
        .padding(start = 12.dp,end = 6.dp),verticalAlignment = Alignment.CenterVertically) {
        Text(summary,color = if (page.error == null) White else Accent,fontSize = 13.sp,modifier = Modifier.weight(1f))
        if (!scanning) PulseTextButton({ model.rescanLibrary() },enabled = !page.busy) { Text("全库扫描") }
        else PulseTextButton({ details = true }) { Text("详情") }
        Icon(Icons.Rounded.ChevronRight,null,Modifier.size(17.dp),tint = Soft)
    }
    if (details) AlertDialog(onDismissRequest = { details = false },containerColor = Panel,
        title = { Text("扫描详情",color = White) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(summary,color = Accent)
                if (page.error == null) page.scanMessage?.let { Text(it,color = Soft) }
                for (source in api.leaves) {
                    val state = page.scanSources[source.tag] ?: continue
                    val name = if (api.sources.isEmpty()) model.profiles.label(source.account) else api.label(source.tag)
                    val status = when {
                        state.problem != null -> "未完成"
                        state.finished -> "已完成"
                        scanning -> "读取中"
                        else -> "已停止"
                    }
                    Column {
                        Text(name,color = White)
                        Text("$status · ${state.count} 首",color = Soft)
                        state.problem?.let { Text(it,color = Accent,fontSize = 13.sp) }
                    }
                }
                if (!scanning && page.error != null) Text("当前列表显示 ${page.items.size} 首",color = Soft)
                Text("全库扫描会重新读取当前来源及其音乐库，仅统计歌曲。聚合模式下同一首歌可点叠层图标查看不同来源。",
                    color = Soft,fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton({ details = false }) { Text("关闭") } },
        dismissButton = {
            if (scanning) TextButton({ page.cancelScan() }) { Text("停止扫描") }
            else TextButton({ model.rescanLibrary() },enabled = !page.busy) { Text("全库扫描") }
        })
}
