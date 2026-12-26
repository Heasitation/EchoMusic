package app.echobay.music

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

@Composable internal fun LineMenu(model: MusicModel, account: Account, manage: (ServerLine?) -> Unit) {
    var expanded by remember(account.keyId) { mutableStateOf(false) }
    var checking by remember(account.keyId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val current = account.currentLine
    Box {
        PulseTextButton({ expanded = true },enabled = !checking) {
            Line(if (checking) "核验中…" else (if (account.lines.automatic) "自动 · " else "") + current.label,
                13,Accent,true,Modifier.weight(1f,fill = false))
            Icon(Icons.Rounded.KeyboardArrowDown,"选择线路",Modifier.size(17.dp).disclosure(expanded),tint = Accent)
        }
        DropdownMenu(expanded,{ expanded = false },containerColor = Panel,modifier = Modifier.width(226.dp)) {
            account.allLines.forEach { line ->
                DropdownMenuItem(text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Line(line.label,14,if (line == current) Accent else White,modifier = Modifier.weight(1f))
                        if (line == current) Icon(Icons.Rounded.Check,"当前线路",Modifier.size(17.dp),tint = Accent)
                    }
                },trailingIcon = {
                    Glyph(Icons.Rounded.Edit,"编辑${line.label}",Soft,17) { expanded = false; manage(line) }
                },onClick = {
                    expanded = false
                    checking = true
                    scope.launch {
                        try { model.selectLine(account,line)?.let(model::toast) }
                        finally { checking = false }
                    }
                })
            }
            HorizontalDivider(color = White.copy(.08f))
            DropdownMenuItem(text = { Text("线路管理") },leadingIcon = {
                Icon(Icons.Rounded.Tune,null,Modifier.size(18.dp))
            },onClick = { expanded = false; manage(null) })
        }
    }
}

@Composable internal fun LineSettings(model: MusicModel, account: Account, initial: ServerLine?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val config = account.lines
    var report by remember { mutableStateOf<LineReport?>(null) }
    var measuredAt by remember { mutableLongStateOf(0L) }
    var full by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(initial) }
    var adding by remember { mutableStateOf(initial != null) }
    var removing by remember { mutableStateOf<ServerLine?>(null) }

    fun save(next: ServerLines): Boolean {
        if (!model.saveLines(account,next)) {
            message = "F04 · 未能保存线路，请重试"
            return false
        }
        message = null
        return true
    }

    fun probe(candidate: ServerLines, bandwidth: Boolean = false) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                val result = model.lineTester.check(account.copy(lines = candidate),bandwidth)
                report = result
                full = bandwidth
                measuredAt = SystemClock.elapsedRealtime()
                val best = result.best(account.endpoint)
                if (best == null) {
                    message = "L07 · 没有通过核验的线路，已保留当前选择"
                    return@launch
                }
                val selected = if (candidate.automatic) best.takeUnless { it == account.base } else candidate.selected
                save(candidate.copy(serverId = result.serverId,selected = selected))
            } finally { busy = false }
        }
    }

    fun back() {
        if (!adding || busy) close() else {
            adding = false
            message = null
        }
    }
    val scroll = rememberScrollState()
    LayerBack { back() }
    PageTurn(adding,if (adding) 1 else 0,resize = true) { editor ->
        Column(Modifier.fillMaxWidth().verticalScroll(if (editor) rememberScrollState() else scroll)
            .padding(horizontal = 18.dp).padding(bottom = 24.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(Icons.Rounded.ChevronLeft,"返回",White) { back() }
                Column(Modifier.weight(1f)) {
                    Line(if (!editor) "线路管理" else if (editing == null) "添加线路" else "编辑线路",20,bold = true)
                    Line(model.profiles.title(account),12,Soft)
                }
                if (!editor) PulseTextButton({ probe(config,bandwidth = true) },enabled = !busy) {
                    Icon(Icons.Rounded.Speed,null,Modifier.size(19.dp))
                    Text(" 全部测速")
                }
            }
            if (busy) Text(if (editor) "正在核验服务…" else "正在检测线路…",color = Accent,fontSize = 13.sp)
            message?.let { Text(it,color = Accent,fontSize = 14.sp) }
            if (editor) {
                LineEditor(account,editing) { next ->
                    if (save(next)) {
                        report = null
                        adding = false
                        editing = null
                    }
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
                        busy = true
                        scope.launch {
                            try { message = model.selectLine(account,line) }
                            finally { busy = false }
                        }
                    }.padding(start = 14.dp,end = 6.dp,top = 13.dp,bottom = 13.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (current) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                        if (current) "当前线路" else null,Modifier.size(21.dp),tint = if (current) Accent else Soft)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Line(line.label,16,bold = true)
                        val kind = if (line.proxy) "反代 · " else ""
                        Line(kind + line.url,12,Soft)
                        if (!busy) Text(check?.describe(full) ?: "未测速",fontSize = 12.sp,
                            color = if (check?.valid == true) Accent else Soft)
                    }
                    if (!busy) Glyph(Icons.Rounded.Edit,"编辑${line.label}",Soft,18) {
                        editing = line; adding = true; message = null
                    }
                    if (!original && !busy) Glyph(Icons.Rounded.RemoveCircleOutline,"删除线路",Soft,20) { removing = line }
                }
            }
            OutlinedButton({ editing = null; adding = true; message = null },Modifier.fillMaxWidth(),enabled = !busy) {
                Text("添加线路")
            }
            Text("全部测速会为每条通过核验的线路请求 256 KiB 数据。全部可用线路都测得下载速度时，自动选择优先用更快的线路，否则比较响应时间。",
                fontSize = 12.sp,color = Soft)
        }
    }
    removing?.let { line ->
        val selected = line.url == account.endpoint
        AlertDialog({ removing = null },title = { Text("删除「${line.label}」？") },
            text = { Text(if (selected) "删除后将切回「${account.defaultLine.label}」。" else "仅删除此线路，保留账号和音乐库。") },
            dismissButton = { PulseTextButton({ removing = null }) { Text("取消") } },
            confirmButton = { PulseTextButton({
                val kept = config.extra - line
                save(config.copy(extra = kept,selected = config.selected.takeUnless { selected },
                    automatic = config.automatic && kept.isNotEmpty()))
                removing = null
            }) { Text("删除") } })
    }
}

@Composable private fun LineEditor(account: Account, previous: ServerLine?, submit: (ServerLines) -> Unit) {
    val original = previous?.url == account.base
    var proxy by remember { mutableStateOf(previous?.proxy ?: false) }
    var expanded by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(if (original) account.lines.defaultName else
        previous?.label?.takeUnless { it == previous.url.substringAfter("://") }.orEmpty()) }
    var input by remember { mutableStateOf(previous?.url.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    if (!original) Box {
        PulseTextButton({ expanded = true }) {
            Text(if (proxy) "反向代理" else "服务商线路")
            Icon(Icons.Rounded.KeyboardArrowDown,"线路类型",Modifier.size(18.dp))
        }
        DropdownMenu(expanded,{ expanded = false },containerColor = Panel) {
            listOf(false to "服务商线路",true to "反向代理").forEach { (value,title) ->
                DropdownMenuItem(text = { Text(title) },onClick = { proxy = value; expanded = false })
            }
        }
    }
    TextField(name,{ name = it },Modifier.fillMaxWidth(),singleLine = true,shape = Round,
        label = { Text("线路名称（可选）") },
        placeholder = { Text(if (original) "默认线路" else "留空显示域名") })
    TextField(input,{ input = it; error = null },Modifier.fillMaxWidth(),readOnly = original,singleLine = true,shape = Round,
        label = { Text(if (original) "登录地址" else "线路地址") },placeholder = { Text("https://") },isError = error != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    error?.let { Text(it,color = Accent,fontSize = 13.sp) }
    val replacing = !original && previous != null && previous.url == account.endpoint &&
        runCatching { address(input) }.getOrNull() != previous.url
    Text(when {
        original -> "此地址用于登录。要使用其他地址，请添加线路。"
        replacing -> "修改当前地址后会切回「${account.defaultLine.label}」，新地址启用前会核验。"
        else -> "可离线保存。启用前会核验服务，使用时会发送登录凭据，请只添加可信地址。"
    },fontSize = 13.sp,color = Soft)
    Button({
        try { submit(account.editLine(previous,input,name,proxy)) }
        catch (e: IllegalArgumentException) { error = "L08 · " + e.inputHint("请检查线路地址") }
    },Modifier.fillMaxWidth(),enabled = input.isNotBlank()) { Text("保存线路") }
}
