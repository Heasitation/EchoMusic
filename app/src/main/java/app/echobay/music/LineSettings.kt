package app.echobay.music

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import kotlinx.coroutines.launch
import java.util.Locale

private fun LineCheck.describe(full: Boolean): String {
    error?.let { return it }
    val delay = delayMs ?: return "未测速"
    val latency = if (delay == 0L) "<1 ms" else "$delay ms"
    val speed = when {
        mbps != null && mbps < .01 -> " · <0.01 Mbps"
        mbps != null -> " · %.2f Mbps".format(Locale.ROOT,mbps)
        full -> " · " + (speedError ?: "未测得下载速度")
        else -> ""
    }
    return "响应 $latency$speed"
}

@Composable internal fun LineSettings(model: MusicModel, account: Account, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val config = account.lines
    var report by remember { mutableStateOf<LineReport?>(null) }
    var measuredAt by remember { mutableLongStateOf(0L) }
    var full by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<ServerLine?>(null) }

    fun save(next: ServerLines): Boolean {
        if (!model.saveLines(account,next)) {
            message = "F04 · 未能保存线路，请重试"
            return false
        }
        message = null
        return true
    }

    fun probe(candidate: ServerLines, verify: String? = null, bandwidth: Boolean = false) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                val result = model.lineTester.check(account.copy(lines = candidate),bandwidth)
                report = result
                full = bandwidth
                measuredAt = SystemClock.elapsedRealtime()
                if (verify != null && result.results[verify]?.valid != true) {
                    message = result.results[verify]?.error ?: "L04 · 线路未通过核验"
                    return@launch
                }
                val best = result.best(account.endpoint)
                if (best == null) {
                    message = "L07 · 没有通过核验的线路，已保留当前选择"
                    return@launch
                }
                val selected = if (candidate.automatic) best.takeUnless { it == account.base } else candidate.selected
                if (save(candidate.copy(serverId = result.serverId,selected = selected))) adding = false
            } finally { busy = false }
        }
    }

    fun back() {
        if (!adding || busy) close() else {
            adding = false
            message = null
        }
    }
    BackHandler { back() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(Icons.Rounded.ChevronLeft,"返回",White) { back() }
            Column(Modifier.weight(1f)) {
                Line(if (adding) "添加线路" else "线路管理",20,bold = true)
                Line(model.profiles.title(account),12,Soft)
            }
            if (!adding) PulseTextButton({ probe(config,bandwidth = true) },enabled = !busy) {
                Icon(Icons.Rounded.Speed,null,Modifier.size(19.dp))
                Text(" 全部测速")
            }
        }
        if (busy) Text(if (adding) "正在核验服务…" else "正在检测线路…",color = Accent,fontSize = 13.sp)
        message?.let { Text(it,color = Accent,fontSize = 14.sp) }
        if (adding) {
            AddLine(account,busy) { line ->
                probe(config.copy(extra = config.extra + line),verify = line.url)
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth().glass(Round).padding(15.dp),verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Line("自动选择",16,bold = true)
                Text(if (config.extra.isEmpty()) "添加一条备用线路后可开启"
                    else "优先使用低延迟线路，连接失败时尝试切换。点选线路改为手动。",
                    fontSize = 12.sp,color = Soft)
            }
            Switch(config.automatic,{ enabled ->
                // Keep the bandwidth comparison when enabling auto just after a speed test.
                val recent = report?.takeIf {
                    full && SystemClock.elapsedRealtime() - measuredAt < 60_000 &&
                        it.serverId == config.serverId && it.results.keys == account.allLines.map { line -> line.url }.toSet()
                }?.best(account.endpoint)
                when {
                    !enabled -> save(config.copy(automatic = false))
                    recent != null -> save(config.copy(automatic = true,selected = recent.takeUnless { it == account.base }))
                    else -> probe(config.copy(automatic = true))
                }
            },enabled = !busy && config.extra.isNotEmpty())
        }
        for (line in account.allLines) {
            val current = account.endpoint == line.url
            val original = line.url == account.base
            val check = report?.results?.get(line.url)
            Row(Modifier.fillMaxWidth().glass(Round,if (current) Accent.copy(.12f) else White.copy(.02f))
                .clickable(enabled = !busy) {
                    val next = config.copy(automatic = false,selected = line.url.takeUnless { original })
                    if (original || current) save(next) else probe(next,verify = line.url)
                }.padding(start = 14.dp,end = 6.dp,top = 13.dp,bottom = 13.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(if (current) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    if (current) "当前线路" else null,Modifier.size(21.dp),tint = if (current) Accent else Soft)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Line(line.label,16,bold = true)
                    val kind = if (original) "" else if (line.proxy) "我的反代 · " else "服务商 · "
                    Line(kind + line.url,12,Soft)
                    if (!busy) Text(check?.describe(full) ?: "未测速",fontSize = 12.sp,
                        color = if (check?.valid == true) Accent else Soft)
                }
                if (!original && !busy) Glyph(Icons.Rounded.RemoveCircleOutline,"删除线路",Soft,20) { removing = line }
            }
        }
        OutlinedButton({ adding = true; message = null },Modifier.fillMaxWidth(),enabled = !busy) {
            Text("添加线路")
        }
        Text("全部测速会为每条通过核验的线路请求 256 KiB 数据。全部可用线路都测得下载速度时，自动选择优先用更快的线路，否则比较响应时间。",
            fontSize = 12.sp,color = Soft)
    }
    removing?.let { line ->
        val selected = line.url == account.endpoint
        AlertDialog({ removing = null },title = { Text("删除「${line.label}」？") },
            text = { Text(if (selected) "删除当前线路后将切回服务商原线。" else "仅删除此线路，保留账号和音乐库。") },
            dismissButton = { PulseTextButton({ removing = null }) { Text("取消") } },
            confirmButton = { PulseTextButton({
                val kept = config.extra - line
                save(config.copy(extra = kept,selected = config.selected.takeUnless { selected },
                    automatic = config.automatic && kept.isNotEmpty()))
                removing = null
            }) { Text("删除") } })
    }
}

@Composable private fun AddLine(account: Account, busy: Boolean, submit: (ServerLine) -> Unit) {
    var proxy by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilterChip(!proxy,{ proxy = false },{ Text("服务商") },enabled = !busy)
        FilterChip(proxy,{ proxy = true },{ Text("我的反代") },enabled = !busy)
    }
    TextField(name,{ name = it },Modifier.fillMaxWidth(),enabled = !busy,singleLine = true,shape = Round,
        label = { Text("线路名称（可选）") })
    TextField(input,{ input = it; error = null },Modifier.fillMaxWidth(),enabled = !busy,singleLine = true,shape = Round,
        label = { Text("线路地址") },placeholder = { Text("https://") },isError = error != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    error?.let { Text(it,color = Accent,fontSize = 13.sp) }
    Text("仅添加你信任的同一台 Emby 服务器的线路。测速不携带账号凭据，使用线路时会向该地址发送登录会话。",
        fontSize = 13.sp,color = Soft)
    Button({
        try {
            val url = lineAddress(input,account.base)
            requireInput(account.lines.extra.none { it.url == url }) { "该线路已存在" }
            submit(ServerLine(url,name.trim().ifBlank { url.substringAfter("://") },proxy))
        } catch (e: IllegalArgumentException) { error = "L08 · " + e.inputHint("请检查线路地址") }
    },Modifier.fillMaxWidth(),enabled = !busy && input.isNotBlank()) { Text("核验并添加") }
}
