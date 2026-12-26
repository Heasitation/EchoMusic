package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.*
import coil.compose.AsyncImage

@Composable private fun ChartArt(hit: ChartEntry, modifier: Modifier) {
    Box(modifier.glass(RoundedCornerShape(13.dp),Accent.copy(.12f)),contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.MusicNote,null,Modifier.size(25.dp),tint = Accent)
        hit.image?.let { AsyncImage(it,null,Modifier.fillMaxSize(),contentScale = ContentScale.Crop) }
    }
}

@Composable internal fun ChartShelf(model: MusicModel, open: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { open("") }.padding(start = 20.dp,end = 16.dp,top = 19.dp,bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Line("榜单热歌",21,bold = true,modifier = Modifier.weight(1f))
        Line("全部榜单",13,Accent)
        Icon(Icons.Rounded.ChevronRight,null,Modifier.size(20.dp),tint = Accent)
    }
    if (model.boards.isEmpty()) {
        ChartStatus(model)
        return
    }
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // Feeds arrive out of order. Anchor the shelf by position so a late
        // leading board stays visible instead of following the first response.
        itemsIndexed(model.boards) { index,board ->
            val color = listOf(Color(0xff9b385a),Color(0xff394e97),Color(0xff116859),Color(0xff704292),Color(0xffab5a34))[index%5]
            Column(Modifier.fillParentMaxWidth(.82f).glass(RoundedCornerShape(22.dp),color.copy(.46f))
                .clickable { open(board.name) }.padding(14.dp),verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Rounded.TrendingUp,null,Modifier.size(21.dp),tint = White)
                    Line(board.name,16,bold = true,modifier = Modifier.padding(start = 8.dp).weight(1f))
                    Icon(Icons.Rounded.ChevronRight,"查看${board.name}",tint = White)
                }
                board.tracks.take(3).forEachIndexed { rank,hit ->
                    Row(Modifier.fillMaxWidth().clickable { model.chooseHit(hit) },verticalAlignment = Alignment.CenterVertically) {
                        ChartArt(hit,Modifier.size(43.dp))
                        Line("0${rank+1}",13,White.copy(.74f),true,Modifier.padding(horizontal = 10.dp))
                        Column(Modifier.weight(1f)) {
                            Line(hit.title,14,bold = true)
                            Line(hit.artist,12,White.copy(.68f))
                        }
                        if (model.matching == hit) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth = 2.dp)
                    }
                }
            }
        }
    }
}

@Composable private fun ChartStatus(model: MusicModel) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp,vertical = 10.dp),verticalAlignment = Alignment.CenterVertically) {
        if (model.chartsLoading) CircularProgressIndicator(Modifier.size(20.dp),strokeWidth = 2.dp)
        else {
            Line("暂时没有可用榜单",14,Soft,modifier = Modifier.weight(1f))
            PulseTextButton({ model.refreshCharts(true) }) { Text("重试") }
        }
    }
}

@Composable internal fun ChartScreen(model: MusicModel, initial: String) {
    var chosen by remember(initial) { mutableStateOf(initial) }
    val boards = model.boards
    val board = boards.find { it.name == chosen } ?: boards.firstOrNull()
    if (board == null) { ChartStatus(model); return }
    Column(Modifier.fillMaxSize()) {
        LazyRow(contentPadding = PaddingValues(horizontal = 18.dp),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(boards,key = { it.name }) { b ->
                FilterChip(board == b,{ chosen = b.name },{ Text(b.name) },shape = CircleShape)
            }
        }
        Row(Modifier.padding(start = 20.dp,end = 8.dp),verticalAlignment = Alignment.CenterVertically) {
            Line("${board.tracks.size} 首" + if (board.stale) " · 已缓存" else "",13,Soft,modifier = Modifier.weight(1f))
            if (model.chartsLoading) CircularProgressIndicator(Modifier.padding(12.dp).size(19.dp),strokeWidth = 2.dp)
            else Glyph(Icons.Rounded.Refresh,"刷新榜单",Accent,20) { model.refreshCharts(true) }
        }
        val positions = remember { mutableMapOf<String,LazyListState>() }
        PageTurn(board.name,boards.indexOf(board),Modifier.fillMaxSize()) { name ->
            val shown = boards.firstOrNull { it.name == name } ?: return@PageTurn
            val position = positions.getOrPut(name) { LazyListState() }
            LazyColumn(Modifier.fillMaxSize(),state = position,contentPadding = PaddingValues(bottom = 16.dp)) {
                itemsIndexed(shown.tracks) { rank,hit ->
                    Row(Modifier.fillMaxWidth().clickable { model.chooseHit(hit) }.padding(horizontal = 19.dp,vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line((rank+1).toString().padStart(2,'0'),16,if (rank < 3) Accent else Soft,true,Modifier.width(35.dp))
                        ChartArt(hit,Modifier.size(53.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
                            Line(hit.title,16,bold = true)
                            Line(hit.artist,13,Soft)
                        }
                        if (model.matching == hit) CircularProgressIndicator(Modifier.size(20.dp),strokeWidth = 2.dp)
                        else Icon(Icons.Rounded.PlayArrow,null,Modifier.size(23.dp),tint = Soft)
                    }
                }
            }
        }
    }
}

@Composable internal fun ChangeChartSource(model: MusicModel, track: ChartEntry) {
    val current = model.api ?: return
    val app = model.getApplication<TideApp>()
    val choices = remember(current,model.profiles,model.phoneAllowed) {
        buildList {
            if (model.profiles.saved.isNotEmpty()) app.source(model.profiles,SourceMode.ALL)?.let { add(it) }
            model.profiles.saved.forEach { add(Emby(it)) }
            if (model.phoneAllowed) add(model.phone)
        }.filterNot { it.account == current.account }
    }
    AlertDialog(onDismissRequest = { model.missed = null },containerColor = Panel,
        title = { Text("切换播放来源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(model.matchError,color = Soft)
                choices.forEach { source ->
                    val a = source.account
                    PulseTextButton({ model.chooseHit(track,source) }) {
                        Text(model.profiles.label(a))
                    }
                }
                if (choices.isEmpty()) PulseTextButton({ model.missed = null; model.adding = true }) { Text("添加服务") }
            }
        },
        dismissButton = { PulseTextButton({ model.missed = null }) { Text("取消") } },
        confirmButton = { PulseTextButton({ model.chooseHit(track) }) { Text("原来源重试") } })
}
