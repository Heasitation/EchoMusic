package app.echobay.music

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.InputStream

internal fun readPlaylist(input: InputStream): String {
    val data = input.buffered().use { stream ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            requireInput(out.size() + count <= 4 * 1024 * 1024) { "文件过大，请分成 4 MB 以内的歌单" }
            out.write(buffer,0,count)
        }
        out.toByteArray()
    }
    if (data.size >= 4 && data[0] == 80.toByte() && data[1] == 75.toByte() && data[2] == 3.toByte() && data[3] == 4.toByte())
        return readWorkbook(data)
    val text = when {
        data.size >= 2 && (data.take(2) == listOf<Byte>(-1,-2) || data.take(2) == listOf<Byte>(-2,-1)) ->
            String(data,Charsets.UTF_16)
        else -> String(data,Charsets.UTF_8).let {
            if ('\uFFFD' in it) String(data,charset("GB18030")) else it
        }
    }
    requireInput('\u0000' !in text && '\uFFFD' !in text) { "无法识别文件，请改用 CSV 或 XLSX 导出" }
    return text
}

@Composable internal fun ColumnScope.ExternalPlaylist(model: MusicModel, list: UserList?, saving: Boolean, back: () -> Unit,
                                                      confirm: (String,List<Entry>) -> Unit) {
    val source = model.api ?: return
    val scope = rememberCoroutineScope()
    val resolver = model.getApplication<TideApp>().contentResolver
    val library = remember(source) { model.page(Query(Kind.ALL)) }
    var title by remember { mutableStateOf(list?.name.orEmpty()) }
    var pasted by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<String?>(null) }
    val lineCount = remember(file) { file?.lineSequence()?.count() ?: 0 }
    var reversed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<List<ImportMatch>?>(null) }
    var failures by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    fun run(action: suspend () -> Unit) {
        if (busy || saving) return
        busy = true
        message = null
        task = scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { message = "I01 · " + e.inputHint("歌单格式无法识别") }
            catch (e: Exception) { message = e.issue(Issue("I02","读取失败，请检查文件或网络后重试")).text }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            file = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.let(::readPlaylist) ?: throw InputError("无法读取文件")
            }
        }
    }
    fun up() {
        when {
            saving -> Unit
            busy -> task?.cancel()
            failures -> failures = false
            report != null -> report = null
            else -> back()
        }
    }
    LayerBack { up() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回",Accent) { up() }
        Line("导入外部歌单",21,bold = true)
    }
    PageTurn(report != null,if (report == null) 0 else 1,Modifier.weight(1f).fillMaxWidth()) { review ->
        Column(Modifier.fillMaxSize()) {
            val result = if (review) remember { report } else null
            if (result == null) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("在「" + model.profiles.title(source.account) + "」中匹配，切换到聚合可查找所有来源。",
                        color = Soft,fontSize = 13.sp)
                    if (list == null) TextField(title,{ title = it },Modifier.fillMaxWidth(),singleLine = true,
                        label = { Text("新歌单名称") },shape = Round,enabled = !busy)
                    if (file == null) {
                        TextField(pasted,{ pasted = it },Modifier.fillMaxWidth(),minLines = 4,maxLines = 7,
                            label = { Text("粘贴曲目列表") },placeholder = { Text("歌名 - 歌手，每行一首，也可粘贴公开歌单长链接") },
                            shape = Round,enabled = !busy)
                    } else {
                        Line("已选择文件 · " + lineCount + " 行",15,Accent)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton({ picker.launch(arrayOf("*/*")) },enabled = !busy) {
                            Text(if (file == null) "选择歌单文件" else "更换文件")
                        }
                        if (file != null) PulseTextButton({ file = null },enabled = !busy) { Text("改用粘贴") }
                    }
                    Text("支持网易云音乐、QQ 音乐公开歌单长链接，以及 CSV、TSV、XLSX、JSON、M3U / M3U8、PLS 和 TXT。无表头时按下方顺序读取。",
                        color = Soft,fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilterChip(!reversed,{ reversed = false },{ Text("歌名 - 歌手") },enabled = !busy)
                        FilterChip(reversed,{ reversed = true },{ Text("歌手 - 歌名") },enabled = !busy)
                    }
                    message?.let { Text(it,color = Accent) }
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth(),color = Accent)
                        Line(if (library.busy) "读取曲库 · 已加载 ${library.indexedCount} 首" else "正在读取歌单",14,Soft)
                    }
                }
                Button({
                    if (busy) task?.cancel() else run {
                        val raw = file ?: pasted
                        val structured = raw.trimStart().let { it.startsWith("[") || it.startsWith("{") }
                        val publicList = if (file == null && !structured) PublicPlaylist.parse(pasted) else null
                        val rows = if (publicList != null) publicList.read() else withContext(Dispatchers.Default) {
                            requireInput(structured || raw.trim().contains('\n') || !raw.contains("://")) {
                                "未识别公开歌单长链接，请使用导出文件或粘贴曲目列表"
                            }
                            parsePlaylist(raw,reversed)
                        }
                        requireInput(rows.isNotEmpty()) { "没有可读取的歌曲" }
                        requireInput(rows.size <= 10000) { "单次最多匹配 10000 首，请分批导入" }
                        requireInput(list != null || model.userLists.lists.none { it.name.equals(title.trim(),true) }) {
                            "已有同名歌单，请改名或在原歌单中追加"
                        }
                        snapshotFlow { library.busy }.first { !it }
                        library.load(model,indexed = true,manual = library.error != null)
                        library.error?.let { message = it; return@run }
                        val entries = library.items
                        val variants = library.variants
                        report = withContext(Dispatchers.Default) {
                            matchPlaylist(rows,source,entries,variants,list?.entries.orEmpty().mapTo(hashSetOf()) { it.id })
                        }
                        failures = false
                    }
                },Modifier.fillMaxWidth().padding(16.dp), enabled = busy ||
                    (file != null || pasted.isNotBlank()) && title.isNotBlank()) {
                    Text(if (busy) "取消" else "开始匹配")
                }
            } else {
                val matched = remember(result) { result.filter { it.issue == null } }
                val missed = remember(result) { result.filter { it.issue != null } }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
                    Line("匹配 ${matched.size} 首",16,Accent,true,Modifier.weight(1f))
                    FilterChip(failures,{ failures = !failures },{ Text("未导入 ${missed.size}") },enabled = missed.isNotEmpty())
                }
                library.notice?.let { Text(it,Modifier.padding(horizontal = 16.dp),fontSize = 13.sp,color = Accent) }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),contentPadding = PaddingValues(horizontal = 18.dp)) {
                    items(if (failures) missed else result) { match ->
                        val song = match.songs.firstOrNull()
                        Column(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
                            Line(match.row.title.ifBlank { "未命名" } + " · " + match.row.artist,15,bold = true)
                            Line(match.issue ?: song?.let { it.title + " · " + it.artist + " · " + it.album }.orEmpty(),
                                13,if (song == null) Accent else Soft)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(14.dp),verticalAlignment = Alignment.CenterVertically) {
                    PulseTextButton({ report = null },enabled = !saving) { Text("重新匹配") }
                    Button({ confirm(title,matched.flatMap { it.songs }) },Modifier.weight(1f),
                        enabled = matched.isNotEmpty() && !saving) { Text("确认导入 ${matched.size} 首") }
                }
            }
        }
    }
}
