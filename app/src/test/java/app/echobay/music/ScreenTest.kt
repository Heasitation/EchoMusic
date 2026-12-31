package app.echobay.music

import android.graphics.Bitmap
import android.media.AudioManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import okhttp3.mockwebserver.*
import okio.Buffer
import org.robolectric.Robolectric
import org.robolectric.Shadows
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.awaitCancellation
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @Test fun replacingSearchCancelsBlockedCallAndKeepsNewResults() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocked = java.util.concurrent.atomic.AtomicReference<okhttp3.Call>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.queryParameter("SearchTerm") == "旧") blocked.set(chain.call())
            chain.proceed(chain.request())
        }.build()
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val term = request.requestUrl?.queryParameter("SearchTerm") ?: return MockResponse().setResponseCode(404)
                    if (term == "旧") {
                        entered.countDown()
                        release.await(15,java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("""{"Items":[{"Id":"1","Name":"$term-result","Type":"Audio"}],"TotalRecordCount":1}""")
                }
            }
            val one = Account(web.url("/a").toString(),"one","u","test","device")
            model.profiles = Profiles(listOf(one))
            model.api = Emby(one,client)
            val term = androidx.compose.runtime.mutableStateOf("旧")
            try {
                compose.setContent { MaterialTheme(colorScheme = theme) {
                    Column(Modifier.fillMaxSize()) { SongSearch(model,term.value) {} }
                } }
                compose.waitUntil(8000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    entered.count == 0L
                }
                compose.runOnIdle { term.value = "新" }
                compose.waitUntil(8000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    compose.onAllNodesWithText("新-result").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("旧-result").assertDoesNotExist()
                Assert.assertTrue("Superseded search still occupies a connection",blocked.get().isCanceled())
            } finally { release.countDown() }
        }
    }


    @Test fun switchingToCellularKeepsScanningUntilPlaybackNeedsBuffer() {
        MockWebServer().use { web ->
            val app = model.getApplication<TideApp>()
            val link = kotlinx.coroutines.flow.MutableStateFlow(LinkState(wifi = true,validated = true,metered = false))
            model.resourceScans.links = link
            val account = Account(web.url("/").toString(),"demo","u","test","device",usePortal = true)
            model.profiles = Profiles(listOf(account))
            val server = Emby(account)
            model.api = server
            val key = account.keyId
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.requestUrl!!.pathSegments.last().toIntOrNull()
                    if (id == null) {
                        link.value = LinkState(validated = true,metered = true)
                        val rows = (1..8).joinToString(",") { """{"id":$it}""" }
                        return MockResponse().setBody("""{"items":[$rows],"hasMore":false,"totalCount":8}""")
                    }
                    if (id <= 4) app.playbackBusy.value = true
                    return MockResponse().setBody("""{"item":{"id":$id,"sources":[{"id":$id,"name":"Track $id"}]}}""")
                }
            }
            fun await(check: () -> Boolean) = compose.waitUntil(15000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                check()
            }
            try {
                compose.runOnIdle { model.resourceScans.start(server,true) }
                await { model.resourceScans.status[key]?.contains("播放缓冲") == true }
                Assert.assertEquals(5,web.requestCount)
                Assert.assertNull(model.resources[key]?.scannedSongs)
                app.playbackBusy.value = false
                await { key !in model.resourceScans.status }
                Assert.assertEquals(9,web.requestCount)
                Assert.assertEquals(8,model.resources[key]?.scannedSongs)
            } finally { app.playbackBusy.value = false }
        }
    }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val model by lazy { MusicModel(ApplicationProvider.getApplicationContext<TideApp>()) }

    @Test fun pollingStopsWhenCoveredOrStoppedAndRestartsOnceWhenVisible() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val active = mutableStateOf(true)
        var starts = 0
        var stops = 0
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalLayerActive provides active.value) {
                VisiblePolling(Unit) {
                    starts++
                    try { awaitCancellation() } finally { stops++ }
                }
            }
        }
        fun checkCounts(expectedStarts: Int, expectedStops: Int) = compose.runOnIdle {
            Assert.assertEquals(expectedStarts, starts)
            Assert.assertEquals(expectedStops, stops)
        }
        checkCounts(0, 0)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        checkCounts(1, 0)
        compose.runOnIdle { active.value = false }
        checkCounts(1, 1)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { active.value = true }
        checkCounts(1, 1)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        checkCounts(2, 1)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        checkCounts(2, 2)
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        checkCounts(3, 2)
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = compose.runOnIdle { compose.activity.window.decorView.drawToBitmap() }
        val file = File("build/screens/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun captureSheet(name: String) {
        compose.waitForIdle()
        val bitmap = compose.runOnIdle {
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            dialog.window!!.decorView.drawToBitmap()
        }
        val file = File("build/screens/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun chartShelfStartsAtLeftWhenEarlierBoardsArriveLate() {
        fun board(name: String) = ChartBoard(name,listOf(ChartEntry("歌曲","歌手")))
        val first = board("Apple Music · 中国")
        val second = board("iTunes · 台湾")
        val fast = board("Deezer")
        val last = board("Apple Music · 日本")
        model.boards = listOf(fast,last)
        compose.setContent { MaterialTheme(colorScheme = theme) { Column { ChartShelf(model) {} } } }
        compose.onNodeWithText(fast.name).assertIsDisplayed()
        compose.runOnIdle { model.boards = listOf(first,second,fast,last) }
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
        compose.runOnIdle { model.boards = listOf(first,second,fast.copy(stale = true),last) }
        compose.onNodeWithText(fast.name).assertIsDisplayed()
        compose.onNodeWithText(first.name).assertIsNotDisplayed()
    }

    @Test fun login() {
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { Login(model) } } }
        compose.onNodeWithText("使用服务商提供的 Emby 账号登录").assertDoesNotExist()
        compose.onNodeWithText("连接并登录").assertIsNotEnabled()
        capture("login")
        compose.onNodeWithText("服务器地址（含端口）").performTextInput("https://music.example.com")
        compose.onNodeWithText("用户名").performTextInput("listener")
        compose.onNodeWithText("连接并登录").assertIsEnabled()
    }

    private fun cover(variant: Int = 0): String {
        val file = File(compose.activity.cacheDir, "test-cover-$variant.png")
        val image = Bitmap.createBitmap(840, 840, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(image)
        val brush = android.graphics.Paint(1)
        val skies = listOf(
            intArrayOf(0xff282455.toInt(), 0xffcb5169.toInt(), 0xffffc891.toInt()),
            intArrayOf(0xff17495e.toInt(), 0xff40888c.toInt(), 0xffffcb75.toInt()),
            intArrayOf(0xff522567.toInt(), 0xffba7e9f.toInt(), 0xffdaeff5.toInt()),
            intArrayOf(0xff072645.toInt(), 0xff147ba8.toInt(), 0xffd2e7f2.toInt()),
            intArrayOf(0xff6a2f20.toInt(), 0xffd37518.toInt(), 0xffead0b0.toInt()),
            intArrayOf(0xff152828.toInt(), 0xff426144.toInt(), 0xffb1dbba.toInt())
        )
        brush.shader = android.graphics.LinearGradient(0f, 0f, 0f, 760f, skies[variant], null, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawPaint(brush)
        brush.shader = null
        brush.color = 0xffffcf96.toInt()
        if (variant % 2 == 0) canvas.drawCircle(530f, 396f, 160f, brush)
        else {
            brush.color = 0xfffff0c4.toInt()
            canvas.drawCircle(235f, 298f, 65f, brush)
        }
        for (i in 0..45) {
            brush.color = if (variant == 0) android.graphics.Color.rgb(116 - i*2, 56 - i, 104 - i)
            else android.graphics.Color.HSVToColor(floatArrayOf((166f + variant*28f)%360, .60f, .48f - i*.008f))
            val path = android.graphics.Path()
            path.moveTo(0f, 840f)
            for (x in 0..840 step 3) {
                val y = 450 + i*10 + 52*kotlin.math.sin(x*.006 + i*.1 + variant) + 21*kotlin.math.sin(x*.016 - i*.08) + variant*17*kotlin.math.cos(x*.008 + variant)
                path.lineTo(x.toFloat(), y.toFloat())
            }
            path.lineTo(840f,840f)
            canvas.drawPath(path, brush)
        }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file.toURI().toString()
    }

    @Test fun playerAndControls() {
        val song = Entry("1", "Echoes of Summer", "潮汐乐队", "海边", cover(), 259000, false, "FLAC", "Audio", 1)
        val audio = compose.activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 7, 0)
        model.playing = true
        model.api = Emby(Account("https://music.example.org","River","2","other","device"))
        model.lyricsCache.put("${model.api!!.account.keyId}|1",Lyrics(emptyList(),"测试",true))
        model.queue = listOf(song)
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model, song) } } }
        compose.onNodeWithText(song.title).assertIsDisplayed()
        compose.onNodeWithContentDescription("媒体音量").assertIsDisplayed()
        compose.onNodeWithContentDescription("歌词").assertDoesNotExist()
        compose.onNodeWithText("定时停止").assertDoesNotExist()
        settle()
        capture("player")
        compose.onNodeWithContentDescription("降低音量").performClick()
        Assert.assertEquals(6,audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        compose.onNodeWithContentDescription("提高音量").performClick()
        Assert.assertEquals(7,audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        compose.onNodeWithText("音频详情").assertDoesNotExist()
        compose.onNodeWithText("队列").assertDoesNotExist()
        compose.onNodeWithContentDescription("展开播放队列和音频详情").assertHasClickAction().performClick()
        compose.onNodeWithText("输出参数").performClick()
        compose.onNodeWithText("音频路径").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回播放队列").performClick()
        compose.onNodeWithText("播放队列 · 1").assertIsDisplayed()
        sheetBack()
        compose.onRoot().performTouchInput { swipeUp() }
        compose.onNodeWithText("播放队列 · 1").assertIsDisplayed()
        val player = compose.runOnIdle {
            androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build().also {
                model.player = it
                it.addListener(model)
            }
        }
        try {
            compose.onNodeWithText("顺序播放").assertIsSelected()
            for (mode in listOf(QueueMode.RANDOM, QueueMode.ONE, QueueMode.ORDER, QueueMode.LOOP)) {
                compose.onNodeWithText(mode.title).performClick()
                compose.waitForIdle()
                compose.runOnIdle {
                    Assert.assertEquals(mode.repeat, player.repeatMode)
                    Assert.assertEquals(mode.shuffle, player.shuffleModeEnabled)
                }
                compose.onNodeWithText(mode.title).assertIsSelected()
                QueueMode.entries.filter { it != mode }.forEach {
                    compose.onNodeWithText(it.title).assertIsNotSelected()
                }
            }
        } finally {
            compose.runOnIdle { player.removeListener(model); model.player = null; player.release() }
        }
        captureSheet("queue-modes")
        compose.onNodeWithContentDescription("播放音质").assertIsDisplayed()
        compose.onNodeWithText("输出参数").assertIsDisplayed()
    }

    @Test fun compactPlayerKeepsPullUpTargetAccessible() {
        val song = Entry("1","很长的曲名".repeat(12),"歌手","",null,180000,false,"FLAC","Audio",1)
        model.queue = listOf(song)
        compose.setContent { MaterialTheme(colorScheme = theme) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density.density, 1.5f)) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(320.dp, 420.dp)) { FullPlayer(model, song) }
                }
            }
        } }
        compose.onNodeWithContentDescription("媒体音量").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("展开播放队列和音频详情")
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("播放队列 · 1").assertIsDisplayed()
        compose.onNodeWithText("输出参数").assertIsDisplayed()
    }

    @Test fun queuePreservesCurrentPositionAndUndoesOnlyItsOwnRemoval() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val source = localSource(app)
        model.api = source
        val song = Entry("11","队列当前曲","歌手","专辑",null,200000,false,"FLAC","Audio",1)
        val other = song.copy(id = "12",title = "待播歌曲")
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        val rows = listOf(song,other,song)
        try {
            actual.setMediaItems(rows.map { source.media(it,0) },0,45678L)
            model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
                override fun prepare() {} // avoid opening a MediaStore file in this queue test
                override fun play() { actual.playWhenReady = true }
            }
            model.queue = rows
            model.current = song
            actual.addListener(model)
            model.lyricsCache.put("${source.account.keyId}|11",Lyrics(emptyList(),"测试",true))
            compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
            compose.onNodeWithContentDescription("展开播放队列和音频详情").performClick()
            compose.onNode(hasText("队列当前曲") and hasContentDescription("当前曲目")).performClick()
            compose.runOnIdle {
                Assert.assertTrue(actual.playWhenReady)
                Assert.assertEquals(45678L,actual.currentPosition)
            }
            compose.onAllNodesWithContentDescription("移出队列").onFirst().performClick()
            compose.onNodeWithText("已移出「待播歌曲」").assertIsDisplayed()
            captureSheet("queue-undo")
            compose.onNodeWithText("撤销").performClick()
            compose.onNodeWithText("待播歌曲").assertIsDisplayed()
            compose.runOnIdle {
                Assert.assertEquals(listOf("11","12","11"),(0 until actual.mediaItemCount).map { actual.getMediaItemAt(it).mediaId })
                Assert.assertEquals(45678L,actual.currentPosition)
                Assert.assertNull(model.removeFromQueue(0,model.queue.first()))
                val undo = checkNotNull(model.removeFromQueue(1,model.queue[1]))
                actual.setMediaItems(listOf(source.media(song,0),source.media(song,0)))
                Assert.assertFalse(undo.restore(model))
                Assert.assertEquals(2,actual.mediaItemCount)
            }
        } finally {
            actual.removeListener(model)
            model.player = null
            actual.release()
        }
    }

    @Test fun queueScrollReturnsToTopBeforeDismissal() {
        model.api = localSource(ApplicationProvider.getApplicationContext<TideApp>())
        val song = Entry("1","第一首","歌手","",null,180000,false,"FLAC","Audio",1)
        model.queue = List(40) { song.copy(id = "$it", title = "队列歌曲 $it") }
        model.trackIndex = 12
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        compose.onRoot().performTouchInput { swipeUp() }
        settle()
        val list = compose.onNode(hasScrollToIndexAction())
        compose.onNodeWithText("队列歌曲 12").assertIsDisplayed()
        list.performScrollToIndex(1)
        list.performTouchInput { swipeDown() }
        settle()
        compose.onNodeWithText("队列歌曲 0").assertIsDisplayed()
        compose.onNodeWithContentDescription("定位当前歌曲").performClick()
        settle()
        compose.onNodeWithText("队列歌曲 12").assertIsDisplayed()
        list.performScrollToIndex(0)
        list.performTouchInput { swipeDown() }
        settle()
        compose.onNodeWithText("播放队列 · 40").assertDoesNotExist()
    }

    private fun checkLetterRail() {
        compose.waitUntil(10000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodesWithContentDescription("首字母索引").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("首字母索引").assertIsDisplayed()
    }

    private fun settle() {
        repeat(12) {
            Thread.sleep(55)
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
        }
    }

    @Test fun searchRetriesOnlyFailedSourcesAndRemembersEachFilter() {
        MockWebServer().use { primary -> MockWebServer().use { secondary ->
            val rows = (1..32).joinToString(",") {
                """{"Id":"$it","Name":"A歌曲${it.toString().padStart(2,'0')}","Type":"Audio","Artists":["甲"]}"""
            }
            val successfulCalls = java.util.concurrent.atomic.AtomicInteger()
            val retryCalls = java.util.concurrent.atomic.AtomicInteger()
            // Album art requests use the same host but aren't additional searches.
            primary.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.queryParameter("SearchTerm") != "歌曲") return MockResponse().setResponseCode(404)
                    successfulCalls.incrementAndGet()
                    return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":32}""")
                }
            }
            secondary.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.queryParameter("SearchTerm") != "歌曲") return MockResponse().setResponseCode(404)
                    if (retryCalls.incrementAndGet() == 1) return MockResponse().setResponseCode(403)
                    return MockResponse().setBody("""{"Items":[{"Id":"b","Name":"B歌曲","Type":"Audio","Artists":["乙"]}],"TotalRecordCount":1}""")
                }
            }
            val one = Account(primary.url("/a").toString(),"one","u","test","device")
            val two = Account(secondary.url("/b").toString(),"two","u","test","device")
            model.profiles = Profiles(listOf(one,two)).rename(one,"甲库").rename(two,"乙库")
            model.api = combine(listOf(Emby(one),Emby(two)))
            compose.setContent { MaterialTheme(colorScheme = theme) {
                Column(Modifier.fillMaxSize()) { SongSearch(model,"歌曲") {} }
            } }
            fun waitFor(text: String) = compose.waitUntil(8000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text,substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitFor("暂不可用")
            waitFor("找到 32 首")
            compose.onNodeWithText("暂不可用",substring = true).performClick()
            compose.onNodeWithText("A歌曲01").assertIsDisplayed()
            waitFor("找到 33 首")
            compose.onNodeWithText("暂不可用",substring = true).assertDoesNotExist()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
            compose.onNodeWithText("A歌曲18").assertIsDisplayed()
            compose.onAllNodesWithText("乙库").onFirst().performClick()
            waitFor("B歌曲")
            compose.onNodeWithText("聚合搜索").performClick()
            compose.onNodeWithText("A歌曲18").assertIsDisplayed()
            Assert.assertEquals(1,successfulCalls.get())
            Assert.assertEquals(2,retryCalls.get())
        } }
    }

    @Test fun longPressEditsAggregateWithoutSelectingOrRemovingServices() {
        val all = (1..3).map { Account("https://music.invalid","user$it","$it","test","device") }
        model.profiles = Profiles(all).rename(all[0],"家庭").rename(all[1],"云端").rename(all[2],"收藏")
        var closed = false
        compose.setContent { MaterialTheme(colorScheme = theme) { SourcePicker(model) { closed = true } } }
        val picker = compose.onNodeWithText("聚合 · 全部来源")
        picker.performTouchInput { longClick() }
        compose.onNodeWithText("家庭").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("已选 2/3 个服务").assertIsDisplayed()
        compose.onNodeWithText("云端").performClick()
        compose.onNodeWithText("收藏").performClick()
        compose.onNodeWithText("完成").assertIsNotEnabled()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle {
            Assert.assertFalse(closed)
            Assert.assertEquals(all,model.profiles.aggregate)
        }
        picker.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        compose.onNodeWithText("家庭").assertIsOn()
        compose.onNodeWithText("已选 3/3 个服务").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
    }

    @Test fun aggregateHeaderLongPressSelectsThreeOfFourAndShortPressStillOpensServices() {
        val all = (1..4).map { Account("https://music.invalid","user$it","$it","test","device") }
        model.profiles = Profiles(all).rename(all.last(),"第四个服务")
        model.api = combine(all.map { Emby(it) })
        var taps = 0
        compose.setContent { MaterialTheme(colorScheme = theme) { ServiceButton(model) { taps++ } } }
        val header = compose.onNodeWithContentDescription("切换服务")
        header.assertHeightIsAtLeast(48.dp).performTouchInput { longClick() }
        compose.onNodeWithText("已选 4/4 个服务").assertIsDisplayed()
        compose.onNodeWithText("第四个服务").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("已选 3/4 个服务").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle {
            Assert.assertEquals(0,taps)
            Assert.assertEquals(all,model.profiles.aggregate)
        }
        header.performClick()
        compose.runOnIdle { Assert.assertEquals(1,taps) }
    }

    @Test fun homeAndLibrary() {
        val server = MockWebServer()
        val covers = List(6) { File(java.net.URI(cover(it))).readBytes() }
        val titles = listOf("夏日回声", "Golden Hour", "城市漫游", "起风之前", "Before Dawn", "星光")
        val artists = listOf("潮汐乐队", "Sunset Echo", "海岸线", "月光列车", "Leo", "南屿")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                if (url.encodedPath.endsWith("Items/Counts")) return MockResponse().setBody(
                    """{"SongCount":6,"AlbumCount":6,"ArtistCount":6}""")
                if (url.encodedPath.endsWith("Images/Primary")) {
                    return MockResponse().setHeader("Content-Type","image/png").setBody(Buffer().write(covers[url.pathSegments[3].toInt() % 100]))
                }
                if (url.encodedPath.endsWith("/Sessions")) return MockResponse().setBody(
                    """[{"UserId":"12","NowPlayingItem":{"Id":"0","Type":"Audio"}},{"UserId":"8","NowPlayingItem":{"Id":"2","Type":"Audio"}},{"UserId":"7","NowPlayingItem":{"Id":"4","Type":"Audio"}}]""")
                val type = url.queryParameter("IncludeItemTypes") ?: "Audio"
                val album = type == "MusicAlbum"
                val rows = titles.indices.joinToString(",") { i ->
                    val id = if (album) 100 + i else i
                    val title = if (album) listOf("海边来信", "Horizon", "远行", "晚风", "Dawn", "云层")[i] else titles[i]
                    """{"Name":"$title","Artists":["${artists[i]}"],"Type":"$type","Id":"$id","RunTimeTicks":${2020000000L + i*90000000L}}"""
                }
                return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":6}""")
            }
        }
        server.start()
        try {
            model.api = Emby(Account(server.url("/music").toString(), "Luna", "1", "test", "device"))
            val alternate = Account(server.url("/second").toString(),"Luna","2","other","device")
            model.profiles = Profiles(listOf(model.api!!.account, alternate)).rename(model.api!!.account,"云端音乐").rename(alternate,"家庭唱片库")
            val songs = (titles + listOf("日落海岸","花火","清晨")).mapIndexed { i,title ->
                ChartEntry(title,artists[i%6],server.url("/music/emby/Items/${i%6}/Images/Primary").toString())
            }
            model.boards = listOf(ChartBoard("Apple Music · 中国",songs),
                ChartBoard("iTunes · 台湾",listOf(ChartEntry("雨后公园","风铃")) + songs.reversed()))
            compose.setContent { MaterialTheme(colorScheme = paletteFor(model.palette).scheme) { Surface(Modifier.fillMaxSize()) { Browse(model) } } }
            // IO runs on real worker threads while the preview clock and Android looper are virtual.
            compose.waitUntil(9000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                model.discovery.picks.isNotEmpty()
            }
            settle()
            compose.onNodeWithText("猜你喜欢").assertIsDisplayed()
            capture("home")
            compose.onAllNodesWithText("今日推荐").onFirst().assertIsDisplayed()
            compose.onNodeWithText("榜单热歌").assertIsDisplayed()
            compose.onNodeWithText("全部榜单").performClick()
            settle()
            capture("charts")
            compose.onNodeWithText("iTunes · 台湾").performClick()
            compose.onNodeWithText("雨后公园").performClick()
            compose.waitUntil(6000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                model.missed != null
            }
            compose.onNodeWithText("切换播放来源").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithContentDescription("返回").performClick()
            compose.onNodeWithContentDescription("切换服务").performClick()
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("青屿").performClick()
            settle()
            Assert.assertEquals(2,model.palette)
            compose.onNodeWithText("32 MB").performClick()
            Assert.assertEquals(32,model.buffer.settings.value.mb)
            compose.onNodeWithContentDescription("返回我的唱片").performClick()
            compose.onNodeWithText("添加服务").assertIsDisplayed()
            compose.onNodeWithText("添加服务").performClick()
            org.junit.Assert.assertTrue(model.adding)
            compose.onNodeWithText("音乐库").performClick()
            compose.onNodeWithText("搜索歌曲").assertIsDisplayed()
            compose.onNodeWithText("本地音乐").assertDoesNotExist()
            compose.onNodeWithText("搜索歌曲").performTextInput("潮汐")
            compose.onNodeWithText("潮汐").performImeAction()
            compose.onNodeWithText("潮汐").assertIsNotFocused()
            settle()
            compose.onNodeWithText("聚合搜索").performClick()
            settle()
            checkLetterRail()
            compose.onAllNodesWithContentDescription("选择歌曲来源").onFirst().assertIsDisplayed()
            capture("search-sources")
            compose.onNodeWithContentDescription("清除").performClick()
            compose.onNodeWithText("艺人").assertIsDisplayed()
            compose.onNodeWithText("我的").performClick()
            settle()
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("待播预缓存").assertIsDisplayed()
            compose.onNodeWithContentDescription("返回我的").performClick()
            settle()
            compose.onNodeWithText("我喜欢的音乐").assertIsDisplayed()
            compose.onNodeWithText("播放历史").assertIsDisplayed()
            compose.onNodeWithText("收藏歌单").assertIsDisplayed()
            checkLetterRail()
            val leftCard = compose.onNodeWithText("播放历史").fetchSemanticsNode().boundsInRoot
            val rightCard = compose.onNodeWithText("收藏歌单").fetchSemanticsNode().boundsInRoot
            val rootWidth = compose.onRoot().fetchSemanticsNode().boundsInRoot.width
            Assert.assertEquals(leftCard.width,rightCard.width,1f)
            Assert.assertEquals(leftCard.left,rootWidth-rightCard.right,1f)
            val playlists = compose.onNodeWithText("自建歌单").fetchSemanticsNode().boundsInRoot
            Assert.assertEquals(leftCard.left, playlists.left, 1f)
            Assert.assertEquals(rightCard.right, playlists.right, 1f)
            val rail = compose.onNodeWithContentDescription("首字母索引").fetchSemanticsNode().boundsInRoot
            val play = compose.onNodeWithContentDescription("播放收藏").fetchSemanticsNode().boundsInRoot
            Assert.assertTrue("索引只能出现在收藏歌曲列表旁", rail.top >= play.bottom)
            capture("personal")
            val likedPage = model.page(Query(Kind.FAVORITES))
            val removed = likedPage.items.first()
            compose.runOnIdle {
                model.favorites.put(model.api!!,removed,false)
                likedPage.updateFavorites(model,model.api!!)
            }
            settle()
            Assert.assertFalse(likedPage.items.any { it.id == removed.id })
            checkLetterRail()
            val last = model.page(Query(Kind.FAVORITES)).items.last()
            compose.runOnIdle { model.current = last }
            compose.onNodeWithContentDescription("定位当前收藏").performClick()
            val favorites = model.page(Query(Kind.FAVORITES))
            compose.mainClock.advanceTimeBy(320)
            compose.runOnIdle {
                val layout = favorites.scroll.layoutInfo
                val row = layout.visibleItemsInfo.first { it.index == layout.totalItemsCount - 2 }
                Assert.assertTrue(row.offset >= 0 && row.offset + row.size <= layout.viewportEndOffset)
            }
            capture("favorite-locate")
            compose.runOnIdle {
                model.current = null
                model.page(Query(Kind.FAVORITES)).scroll.requestScrollToItem(0)
            }
            compose.onNodeWithText("收藏歌单").performClick()
            val saved = model.page(Query(Kind.SAVED_PLAYLISTS))
            compose.waitUntil(10000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                saved.letters != null && !saved.busy
            }
            settle()
            Assert.assertEquals(0,saved.scroll.firstVisibleItemIndex)
            compose.onAllNodesWithContentDescription("取消收藏歌单").onFirst().assertIsDisplayed()
        } finally { server.shutdown() }
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxxhdpi")
    fun fullResolutionLaunch() {
        compose.setContent { MaterialTheme(colorScheme = theme) { LaunchScene() } }
        compose.onNodeWithText("潮音").assertIsDisplayed()
        capture("launch")
    }

    @Test @Config(sdk = [30,35])
    fun lyricClockOnlyFollowsTimedSongs() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val source = localSource(app)
        model.api = source
        val songs = List(3) { Entry("$it","样本 $it","测试","",null,120000,false,"FLAC","Audio",1) }
        val lyrics = listOf(Lyrics(emptyList(),"测试",true),
            Lyrics(listOf(LyricLine(-1,"无时间行")),"测试"),
            Lyrics(List(10) { LyricLine(it * 1000L,"同步行 $it") },"测试"))
        for ((i,song) in songs.withIndex()) model.lyricsCache.put("${source.account.keyId}|${song.id}",lyrics[i])
        val selected = mutableStateOf(songs.first())
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(app).build()
        var position = 6000L
        var reads = 0
        // No media item on the delegate, so the progress bar uses its fallback
        // and only the lyric clock reads the synthetic playback position.
        model.player = object : androidx.media3.common.ForwardingPlayer(player) {
            override fun isPlaying() = true
            override fun getCurrentPosition(): Long { reads++; return position }
        }
        model.playing = true
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,selected.value) } } }
            fun show(index: Int, text: String) {
                compose.runOnIdle { selected.value = songs[index] }
                clock.advanceTimeBy(512)
                compose.onNodeWithText(text).assertIsDisplayed()
                reads = 0
                repeat(20) { position += 16; clock.advanceTimeByFrame() }
                if (lyrics[index].timed) Assert.assertTrue(reads > 0) else Assert.assertEquals(0,reads)
            }
            show(0,"纯音乐")
            show(2,"同步行 6")
            show(1,"无时间行")
        } finally {
            clock.autoAdvance = true
            player.release()
        }
    }

    @Test fun lyricsAndReturn() {
        val song = Entry("song", "夏日回声", "潮汐乐队", "海边", cover(), 224000, true, "FLAC", "Audio", 1)
        model.api = Emby(Account("https://music.example.org","River","2","other","device"))
        val lyrics = LyricParser.text("""[00:00.00]<00:00.00>海<00:00.40>风<00:00.90>吹<00:01.20>过<00:01.50>窗<00:02.00>台
[00:03.30]暮色在海面铺开
[00:07.00]你把夏天写成信
[00:11.00]随潮水寄来
[00:15.50]每一朵浪花的回音
[00:19.00]我都听见
[00:24.20]等星星落到指尖
[00:28.00]晚风把灯火吹远
[00:32.00]船慢慢驶向明天
[00:36.00]留一盏月光在岸边
[00:40.00]你在听吗
[00:43.00]夏日的回声""","音乐服")!!
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        var clock = 4800L
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun isPlaying() = true
            override fun getCurrentPosition() = clock
            override fun seekTo(positionMs: Long) { clock = positionMs }
        }
        model.lyricsCache.put("${model.api!!.account.keyId}|song",lyrics)
        model.playing = true
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        settle()
        lyrics.rows.take(5).forEach { compose.onNodeWithText(it.text).assertIsDisplayed() }
        fun previewBounds(index: Int) = compose.onNodeWithText(lyrics.rows[index].text, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val artistBottom = compose.onNodeWithText(song.artist, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.bottom
        val trackTop = compose.onNodeWithContentDescription("播放进度")
            .fetchSemanticsNode().boundsInRoot.center.y - with(compose.density) { 3.dp.toPx() }
        val topGap = previewBounds(0).top - artistBottom
        val bottomGap = trackTop - previewBounds(4).bottom
        Assert.assertTrue(topGap >= with(compose.density) { 30.dp.toPx() })
        Assert.assertEquals(topGap, bottomGap, with(compose.density) { 3.dp.toPx() })
        Assert.assertTrue(previewBounds(3).center.y - previewBounds(1).center.y >= with(compose.density) { 66.dp.toPx() })
        compose.onNodeWithText(lyrics.rows.last().text).assertDoesNotExist()
        fun film(folderName: String, begin: Long, count: Int) {
            val folder = File("build/preview51/$folderName").also { it.mkdirs() }
            val view = compose.activity.window.decorView
            val frame = Bitmap.createBitmap(view.width / 2, view.height / 2, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(frame).apply { scale(.5f,.5f) }
            val old = clock
            compose.runOnIdle { clock = begin }
            settle()
            compose.mainClock.autoAdvance = false
            try {
                for (step in 0 until count) {
                    compose.runOnUiThread { clock = begin + step * 32L }
                    compose.mainClock.advanceTimeBy(32L)
                    compose.runOnUiThread { view.draw(canvas) }
                    File(folder, "%03d.jpg".format(step)).outputStream().use {
                        frame.compress(Bitmap.CompressFormat.JPEG, 95, it)
                    }
                }
            } finally {
                compose.mainClock.autoAdvance = true
                clock = old
                frame.recycle()
            }
            settle()
        }
        if (System.getenv("ECHO_PREVIEW") == "1") film("mini",4800L,145)
        capture("five")
        compose.runOnIdle { clock = 11500L }
        settle()
        Assert.assertEquals((artistBottom + trackTop) / 2, previewBounds(3).center.y, with(compose.density) { 2.dp.toPx() })
        compose.onNodeWithText("海风吹过窗台").assertDoesNotExist()
        compose.onNodeWithText("我都听见").assertIsDisplayed()
        compose.runOnIdle { clock = 4800L }
        settle()
        compose.onNodeWithText("暮色在海面铺开").performClick()
        settle()
        compose.onNodeWithText("音乐服  ·  逐字时间轴").assertDoesNotExist()
        compose.onNodeWithText("暮色在海面铺开").assertIsDisplayed()
        listOf("媒体音量","更多","下一首","暂停","播放进度","上一首","收藏","取消收藏").forEach {
            compose.onNodeWithContentDescription(it).assertDoesNotExist()
        }
        compose.onNodeWithText(song.artist).assertDoesNotExist()
        capture("words")
        compose.onNodeWithText("回到当前歌词").assertDoesNotExist()
        compose.onNodeWithContentDescription("定位当前歌词").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performTouchInput {
            swipe(center.copy(y = height * .74f), center.copy(y = height * .35f), 550)
        }
        compose.onNodeWithContentDescription("定位当前歌词").assertIsDisplayed()
        capture("locate")
        compose.onNodeWithContentDescription("定位当前歌词").performClick()
        compose.onNodeWithContentDescription("定位当前歌词").assertIsDisplayed()
        compose.onNodeWithText("暮色在海面铺开").assertIsDisplayed()
        if (System.getenv("ECHO_PREVIEW") == "1") {
            compose.runOnIdle { model.alignLyrics(1) }
            film("full",0,218)
            compose.runOnIdle { model.alignLyrics(0) }
        }
        compose.onNodeWithText("暮色在海面铺开").performClick()
        org.junit.Assert.assertEquals(3300L,clock)
        settle()
        compose.onNodeWithContentDescription("歌词同步调整").performClick()
        compose.onNodeWithText("快 0.5 秒").performClick()
        compose.onNodeWithText("+0.5 秒").assertIsDisplayed()
        compose.onNodeWithText("右对齐").performClick()
        Assert.assertEquals(2,model.lyricAlign)
        compose.onNodeWithText("左对齐").performClick()
        Assert.assertEquals(0,model.lyricAlign)
        compose.onNodeWithText("居中").performClick()
        settle()
        Assert.assertEquals(1,MusicModel(ApplicationProvider.getApplicationContext<TideApp>()).lyricAlign)
        capture("alignment")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("快 0.5 秒").assertDoesNotExist()
        compose.onNodeWithContentDescription("歌词同步调整").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回播放界面").performClick()
        compose.onNodeWithContentDescription("媒体音量").assertIsDisplayed()
        actual.release()
    }

    @Test fun recentTimeoutRetriesOnlyMissingSourceByButtonAndPull() {
        MockWebServer().use { web ->
            val good = java.util.concurrent.atomic.AtomicInteger()
            val slow = java.util.concurrent.atomic.AtomicInteger()
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = if (request.path!!.contains("/good/")) "good" else "slow"
                    return MockResponse().setBody("""{"Items":[{"Type":"Audio","Id":"$id","Name":"$id"}],"TotalRecordCount":1}""")
                }
            }
            web.start()
            fun source(id: String): Emby {
                val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                    val url = chain.request().url
                    if (url.queryParameter("IncludeItemTypes") == "Audio" &&
                        url.queryParameter("SortBy") == "DateCreated,SortName") {
                        if (id == "good") good.incrementAndGet()
                        else if (slow.incrementAndGet() < 3) throw java.net.SocketTimeoutException()
                    }
                    chain.proceed(chain.request())
                }.build()
                return Emby(Account(web.url("/$id").toString(),id,id,"test","device"),client)
            }
            model.api = combine(listOf(source("good"),source("slow")))
            val query = Query(Kind.RECENT)
            val page = model.page(query)
            compose.setContent { MaterialTheme(colorScheme = theme) { Songs(model,query,null) { _,_ -> } } }
            fun await(attempt: Int) = compose.waitUntil(15000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                slow.get() >= attempt && !page.busy
            }
            await(1)
            compose.onNodeWithText("N02",substring = true).assertIsDisplayed()
            val original = page.items.single()
            compose.runOnIdle { model.current = original }
            compose.onAllNodesWithText("重试").onFirst().performClick()
            await(2)
            compose.onNodeWithText("连接或读取超时",substring = true).assertIsDisplayed()
            Assert.assertEquals(original,page.items.single())
            compose.onRoot().performTouchInput { swipeDown() }
            await(3)
            compose.onNodeWithText("N02",substring = true).assertDoesNotExist()
            Assert.assertEquals(1,good.get())
            Assert.assertEquals(3,slow.get())
            Assert.assertEquals(original,model.current)
            Assert.assertEquals(2,page.items.distinctBy { it.id }.size)
        }
    }

    @Test fun countsForEachService() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                if (url.encodedPath.contains("/Users/1/") && request.getHeader("X-Emby-Token") == "one") {
                    val type = url.queryParameter("IncludeItemTypes")
                    val count = if (type == "Audio") 12836 else 960
                    return MockResponse().setBody("""{"Items":[{"Type":"$type","Id":"a"}],"TotalRecordCount":$count}""")
                }
                if (url.encodedPath.endsWith("/Views")) return MockResponse().setBody(
                    """{"Items":[{"Id":"f","CollectionType":"movies"},{"Id":"s","CollectionType":"tvshows"}]}""")
                return MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
            }
        }
        server.start()
        try {
            val one = Account(server.url("/music").toString(),"音乐爱好者","1","one","device")
            val two = Account(server.url("/cloud").toString(),"音乐爱好者","2","two","device")
            model.api = Emby(two)
            model.profiles = Profiles(listOf(two,one)).rename(two,"云端音乐").rename(one,"家庭唱片库")
            compose.setContent { MaterialTheme(colorScheme = theme) {
                Surface(modifier = Modifier.fillMaxSize(),color = Panel) {
                    Column(Modifier.padding(top = 50.dp)) { Services(model, {}) }
                }
            } }
            compose.waitUntil(10000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                model.resources.size == 2
            }
            settle()
            listOf("12,836","960").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onAllNodesWithText("0", useUnmergedTree = true).assertCountEquals(2)
            listOf("电影","剧集","MV","艺人").forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
            compose.onNodeWithContentDescription("刷新资源数量").assertIsDisplayed()
            compose.onNodeWithText("我的唱片").assertIsDisplayed()
            val left = compose.onNodeWithText("聚合 · 全部来源").fetchSemanticsNode().boundsInRoot
            val right = compose.onNodeWithText("本地音乐").fetchSemanticsNode().boundsInRoot
            Assert.assertEquals(left.height,right.height,.01f)
            capture("services")
            compose.onNodeWithText("云端音乐").assertIsDisplayed()
            compose.onNodeWithText("家庭唱片库").assertIsDisplayed()
            compose.onAllNodesWithContentDescription("选择线路").onFirst().performClick()
            compose.onNodeWithContentDescription("编辑默认线路").performClick()
            compose.onNodeWithText("编辑线路").assertIsDisplayed()
            compose.onNodeWithText("登录地址").assertIsDisplayed()
            compose.onNodeWithContentDescription("返回").performClick()
            compose.onNodeWithText("默认线路").assertIsDisplayed()
            compose.onNodeWithText("自动选择").assertIsDisplayed()
            compose.onNodeWithText("未测速").assertIsDisplayed()
            compose.onNodeWithText("添加线路").performClick()
            compose.onNodeWithContentDescription("线路类型").performClick()
            compose.onNodeWithText("反向代理").performClick()
            compose.onNodeWithText("线路地址").performTextInput(two.base)
            compose.onNodeWithText("保存线路").performClick()
            compose.onNodeWithText("L08 · 该地址已是默认线路").assertIsDisplayed()
            repeat(2) { compose.onNodeWithContentDescription("返回").performClick() }
            compose.onAllNodesWithContentDescription("编辑服务备注").onFirst().performClick()
            compose.onNodeWithContentDescription("清空备注").performClick()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("云端音乐").assertIsDisplayed()
            Assert.assertEquals(two,model.api!!.account)
        } finally { server.shutdown() }
    }

    @Test fun queuedCountsStayWithTheirAccountAcrossSourceSwitches() {
        MockWebServer().use { web ->
            web.start()
            val base = web.url("/").toString()
            val a = Account(base,"first","a","demo-a","device",usePortal = true)
            val b = Account(base,"second","b","demo-b","device",usePortal = true)
            val link = kotlinx.coroutines.flow.MutableStateFlow(LinkState())
            model.resourceScans.links = link
            model.profiles = Profiles(listOf(a,b))
            model.api = Emby(a)
            model.recordScanCount(b,17)
            web.enqueue(MockResponse().setBody("""{"items":[{"id":1,"sources":[{"id":1,"name":"One"}]}],"hasMore":false}"""))
            fun await(check: () -> Boolean) = compose.waitUntil(10000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                check()
            }
            compose.runOnIdle {
                model.resourceScans.start(Emby(a),true)
                model.resourceScans.start(Emby(a),true)
            }
            await { model.resourceScans.status[a.keyId] == "等待网络连接" }
            Assert.assertEquals(0,web.requestCount)
            compose.runOnIdle {
                model.profiles = model.profiles.activate(b)
                model.api = Emby(b)
                link.value = LinkState(wifi = true,validated = true,metered = true)
            }
            await { model.resourceScans.status.isEmpty() }
            Assert.assertEquals(1,web.requestCount)
            Assert.assertEquals(1,model.resources[a.keyId]?.scannedSongs)
            Assert.assertEquals(17,model.resources[b.keyId]?.scannedSongs)
            Assert.assertEquals(b,model.api?.account)
        }
    }

    @Test @Config(sdk = [30,35])
    fun albumRateLimitKeepsVerifiedSongsAndRetriesOnlyAffectedService() {
        MockWebServer().use { limited ->
            MockWebServer().use { healthy ->
                fun songs(total: Int) = MockResponse().setBody("""{"Items":[{"Id":"1","Type":"Audio"}],"TotalRecordCount":$total}""")
                fun albums() = MockResponse().setBody("""{"Items":[{"Id":"2","Type":"MusicAlbum"}],"TotalRecordCount":42}""")
                fun serve(web: MockWebServer, limitedAlbums: Boolean): java.util.concurrent.atomic.AtomicInteger {
                    val probes = java.util.concurrent.atomic.AtomicInteger()
                    web.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val url = request.requestUrl!!
                            if (!url.encodedPath.endsWith("/Items")) return MockResponse().setResponseCode(404)
                            val n = probes.incrementAndGet()
                            return when (url.queryParameter("IncludeItemTypes")) {
                                "Audio" -> songs(if (!limitedAlbums) 103 else if (n == 1) 8206 else 8207)
                                "MusicAlbum" -> if (limitedAlbums && n == 2) MockResponse().setResponseCode(429) else albums()
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }
                    return probes
                }
                val affected = serve(limited,true)
                val unaffected = serve(healthy,false)
                val a = Account(limited.url("/").toString(),"A","u","test","device")
                val b = Account(healthy.url("/").toString(),"B","u","test","device")
                model.profiles = Profiles(listOf(a,b))
                model.api = Emby(a)
                compose.setContent { MaterialTheme(colorScheme = theme) { Services(model,{}) } }
                fun awaitCounts() = compose.waitUntil(15000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    model.counting.isEmpty() && b.keyId in model.resources
                }
                awaitCounts()
                Assert.assertEquals(103L,model.resources[b.keyId]?.songs)
                Assert.assertEquals(8206L,model.resources[a.keyId]?.songs)
                Assert.assertNull(model.resources[a.keyId]?.albums)
                Assert.assertTrue(model.countErrors[a.keyId].orEmpty().contains("专辑"))
                compose.onNodeWithText("8,206").assertExists()
                compose.onNodeWithText("重试统计").performScrollTo().performClick()
                awaitCounts()
                compose.onNodeWithText("8,207").assertExists()
                Assert.assertEquals(42L,model.resources[a.keyId]?.albums)
                Assert.assertTrue(model.countErrors.isEmpty())
                Assert.assertEquals(2,unaffected.get())
                Assert.assertEquals(4,affected.get())
            }
        }
    }

    @Test fun serviceScreenResumesMissingCountAfterPlaybackAndRetriesOnlyIncompleteScan() {
        MockWebServer().use { web ->
            val probes = java.util.concurrent.atomic.AtomicInteger()
            val broken = java.util.concurrent.atomic.AtomicBoolean(true)
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl!!.encodedPath != "/api/user/media") return MockResponse().setResponseCode(404)
                    probes.incrementAndGet()
                    if (request.requestUrl!!.queryParameter("page") == "2") {
                        if (broken.get()) return MockResponse().setResponseCode(503)
                        return MockResponse().setBody("""{"totalCount":2,"items":[{"id":2,"sources":[{"id":2,"name":"Two"},{"id":3,"name":"Three"}]}],"hasMore":false}""")
                    }
                    return MockResponse().setBody("""{"totalCount":2,"items":[{"id":1,"sources":[{"id":1,"name":"One"}]}],"hasMore":true}""")
                }
            }
            web.start()
            val account = Account(web.url("/").toString(),"demo","user","test","device",usePortal = true)
            val key = account.keyId
            model.profiles = Profiles(listOf(account))
            model.api = Emby(account)
            model.resourceScans.links = kotlinx.coroutines.flow.MutableStateFlow(LinkState(validated = true,metered = true))
            val app = model.getApplication<TideApp>()
            fun await(check: () -> Boolean) = compose.waitUntil(15000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                check()
            }
            app.playbackBusy.value = true
            try {
                compose.setContent { MaterialTheme(colorScheme = theme) { Services(model,{}) } }
                await { model.resourceScans.status[key]?.contains("播放缓冲") == true }
                compose.onNodeWithText("停止统计").performScrollTo().performClick()
                await { key !in model.resourceScans.status }
                Assert.assertEquals(1,probes.get())
                compose.onNodeWithText("继续统计").performScrollTo().performClick()
                await { model.resourceScans.status[key]?.contains("播放缓冲") == true }
                Assert.assertEquals(2,probes.get())
            } finally { app.playbackBusy.value = false }
            await { key in model.countErrors && key !in model.resourceScans.status }
            Assert.assertNull(model.resources[key]?.scannedSongs)
            broken.set(false)
            compose.onNodeWithText("重试统计").performScrollTo().performClick()
            await { model.resources[key]?.scannedSongs == 3 }
            compose.onNodeWithText("3 首").assertExists()
            val requests = probes.get()
            compose.runOnIdle { model.refreshCounts() }
            Assert.assertEquals(requests,probes.get())
            Assert.assertEquals(2L,model.resources[key]?.directory)
        }
    }

    @Test fun portalCountSurvivesRefreshAndPartialRescan() {
        MockWebServer().use { web ->
            val first = """{"totalCount":2,"items":[{"id":1,"sources":[{"id":1,"name":"One"}]}],"hasMore":true}"""
            val last = """{"totalCount":2,"items":[{"id":2,"sources":[{"id":2,"name":"Two"},{"id":3,"name":"Three"}]}],"hasMore":false}"""
            val broken = java.util.concurrent.atomic.AtomicBoolean(false)
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val page = request.requestUrl!!.queryParameter("page")
                    if (page == "2" && broken.get()) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody(if (page == "2") last else first)
                }
            }
            web.start()
            val account = Account(web.url("/").toString(),"demo","user","test","device",usePortal = true)
            model.profiles = Profiles(listOf(account))
            model.api = Emby(account)
            val page = model.page(Query(Kind.ALL))
            compose.setContent { MaterialTheme(colorScheme = theme) { ScanBar(model,page) } }
            fun refresh() {
                compose.runOnIdle { model.refreshCounts(true) }
                compose.waitUntil(10000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    model.counting.isEmpty()
                }
            }
            fun scan() {
                compose.onNodeWithText(if (page.error == null) "全库扫描" else "继续扫描").performClick()
                compose.waitUntil(12000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    !page.busy && page.scanSources.isNotEmpty()
                }
            }
            refresh()
            Assert.assertEquals("未统计",model.resources.getValue(account.keyId).musicTotals().first().second)
            scan()
            Assert.assertNull(page.error)
            Assert.assertEquals(3,model.resources.getValue(account.keyId).scannedSongs)
            broken.set(true)
            scan()
            Assert.assertNotNull(page.error)
            Assert.assertEquals(3,model.resources.getValue(account.keyId).scannedSongs)
            compose.runOnIdle { model.resources.clear() }
            refresh()
            Assert.assertEquals(listOf("上次扫描" to "3 首","音乐目录" to "2"),
                model.resources.getValue(account.keyId).musicTotals())
        }
    }

    @Test fun manualScanCountsSourcesMergesRecordingsAndProtectsPreviousSnapshot() {
        MockWebServer().use { web ->
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    if (url.encodedPath.endsWith("/Views"))
                        return MockResponse().setBody("""{"Items":[{"Id":"music","CollectionType":"music"}]}""")
                    if (url.queryParameter("StartIndex") != "0") return MockResponse().setBody("""{"Items":[]}""")
                    val user = url.pathSegments[2]
                    if (failed.get() && user == "two") return MockResponse().setResponseCode(503)
                    val name = if (url.queryParameter("ParentId") == null) "shared" else user
                    return MockResponse().setBody("""{"Items":[{"Id":"$name","Name":"$name","Artists":["artist"],"Type":"Audio","RunTimeTicks":1800000000}]}""")
                }
            }
            web.start()
            val sources = listOf("one","two").map { Emby(Account(web.url("/").toString(),it,it,it,"device")) }
            model.api = combine(sources)
            model.profiles = Profiles(sources.map { it.account })
            val page = model.page(Query(Kind.ALL))
            compose.setContent { MaterialTheme(colorScheme = theme) { ScanBar(model,page) } }
            fun scan() {
                compose.onNodeWithText(if (page.error == null) "全库扫描" else "继续扫描").performClick()
                compose.waitUntil(12000) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    !page.busy && page.scanSources.size == 2
                }
            }
            scan()
            compose.onNodeWithText("合计 4 首 · 合并后 3 首").assertIsDisplayed()
            Assert.assertEquals(2,page.variants.values.single().size)
            val songs = page.items
            failed.set(true)
            scan()
            Assert.assertEquals(songs,page.items)
            Assert.assertNotNull(page.error)
            compose.onNodeWithText("扫描未完成，保留上次完整曲库").performClick()
            compose.onNodeWithText("HTTP 503",substring = true).assertIsDisplayed()
            compose.onNodeWithText("关闭").performClick()
            failed.set(false)
            scan()
            Assert.assertNull(page.error)
        }
    }

    @Test fun largeLibraryFirstLayoutAndRefreshKeepQueueSnapshot() {
        val seed = Entry("0","Song 0","artist","album",null,180000,false,"FLAC","Audio",1)
        val all = List(20_000) { seed.copy(id = "$it",title = "Song $it") }
        val view = androidx.compose.runtime.mutableStateOf(all.take(50))
        model.queue = all
        model.trackIndex = 15783
        val start = System.nanoTime()
        compose.setContent { MaterialTheme(colorScheme = theme) {
            IndexedSongList(view.value,null,null) { song -> SongRow(song,false,{}) {} }
        } }
        compose.onNodeWithText("Song 0").assertIsDisplayed()
        println("LIB20K composePreview us=${(System.nanoTime()-start)/1000}")
        val refresh = System.nanoTime()
        compose.runOnIdle { view.value = all }
        compose.onNodeWithText("Song 0").assertIsDisplayed()
        println("LIB20K composeFull us=${(System.nanoTime()-refresh)/1000}")
        compose.runOnIdle { view.value = all.filter { it.id.toInt() % 2 == 1 } }
        compose.onNodeWithText("Song 1").assertIsDisplayed()
        Assert.assertEquals("15783",model.queue[model.trackIndex].id)
        Assert.assertEquals(20000,model.queue.size)
    }

    @Test fun dragToFInFullLibrary() {
        val server = MockWebServer()
        val covers = List(6) { File(java.net.URI(cover(it))).readBytes() }
        val titles = listOf("安静","白月光","春日","等风来","Echo","枫","光年","海岸线","Island","久别",
            "空山","流星","梦境","南方","Ocean","破晓","晴天","日落","山海","天空","Until","Velvet","晚风","星空","远方","昨日")
        val artists = listOf("潮汐乐队","日落飞车","海岸线","月光列车","夏末","南屿")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                if (url.encodedPath.endsWith("Images/Primary")) {
                    return MockResponse().setHeader("Content-Type","image/png").setBody(Buffer().write(covers[url.pathSegments[3].toInt() % 6]))
                }
                if (url.queryParameter("SortBy") != "SortName" || url.queryParameter("Filters") != null)
                    return MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
                val start = url.queryParameter("StartIndex")!!.toInt()
                val limit = url.queryParameter("Limit")!!.toInt()
                val rows = (0 until 104).drop(start).take(limit).joinToString { i ->
                    val title = if (i % 26 == 5) listOf("枫","风的形状","Falling","繁星")[i/26]
                        else titles[i%26] + listOf(""," (Live)"," · 夏"," (Acoustic)")[i/26]
                    """{"Name":"$title","Artists":["${artists[i%6]}"],"Type":"Audio","Id":"$i","RunTimeTicks":2040000000}"""
                }
                return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":104}""")
            }
        }
        server.start()
        try {
            val api = Emby(Account(server.url("/music").toString(),"Luna","1","test","device"))
            model.api = api
            model.profiles = Profiles(listOf(api.account))
            compose.setContent { MaterialTheme(colorScheme = paletteFor(1).scheme) { Surface(Modifier.fillMaxSize()) { Browse(model) } } }
            compose.onNodeWithText("音乐库").performClick()
            compose.onNodeWithText("全部歌曲").performClick()
            val page = model.page(Query(Kind.ALL))
            compose.waitUntil(12000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                page.letters != null
            }
            val groups = page.letters!!.groups
            Assert.assertEquals(104,page.items.size)
            val f = groups.indexOfFirst { it.letter == "F" }
            val rail = compose.onNodeWithContentDescription("首字母索引")
            rail.performTouchInput {
                down(center.copy(y = 1f))
                moveTo(center.copy(y = height * (f+.5f)/groups.size),160)
            }
            settle()
            compose.onNodeWithText("枫").assertIsDisplayed()
            compose.onNodeWithText("Falling").assertIsDisplayed()
            Assert.assertEquals(groups[f].row+1,page.scroll.firstVisibleItemIndex)
            capture("alphabet")
            rail.performTouchInput { up() }
            settle()
            compose.onNodeWithText("繁星").assertIsDisplayed()
        } finally { server.shutdown() }
    }

    @Test fun outputProfilesAreSeparate() {
        compose.setContent { MaterialTheme(colorScheme = paletteFor(1).scheme) {
            Surface(Modifier.fillMaxSize(),color = Panel) { OutputSettings(model) {} }
        } }
        compose.onNodeWithText("蓝牙").performClick()
        compose.onNodeWithText("48").performScrollTo().performClick()
        compose.onNodeWithText("120").performScrollTo().performClick()
        compose.onNodeWithText("-6").performScrollTo().performClick()
        val saved = OutputProfile(Engine.TRACK,120,48000,-6)
        Assert.assertEquals(saved,model.outputs.resolve(OutputRoute.BLUETOOTH))
        compose.onNodeWithText("USB DAC").performClick()
        compose.onNodeWithText("随源").assertIsSelected()
        compose.onNodeWithText("蓝牙").performClick()
        compose.onNodeWithText("48").assertIsSelected()
        settle()
        capture("audio-devices")
        compose.onNodeWithText("跟随通用").performClick()
        Assert.assertFalse(model.outputs.independent(OutputRoute.BLUETOOTH))
        Assert.assertEquals(OutputProfile(),model.outputs.resolve(OutputRoute.BLUETOOTH))
        compose.onNodeWithText("有线耳机").performClick()
        compose.onNodeWithText("输出引擎").performClick()
        compose.onNodeWithText("AAudio").performClick()
        compose.onNodeWithText("采样率 · kHz").assertDoesNotExist()
        compose.onNodeWithText("60").performScrollTo().performClick()
        Assert.assertEquals(OutputProfile(Engine.AAUDIO,60),model.outputs.resolve(OutputRoute.WIRED))
    }

    @Test fun engineAndCar() {
        compose.setContent { MaterialTheme(colorScheme = theme) {
            Surface(Modifier.fillMaxSize(),color = Panel) {
                Column(Modifier.padding(top = 28.dp)) { OutputPreferences(model) }
            }
        } }
        compose.onNodeWithText("输出引擎").performClick()
        Engine.entries.forEach {
            compose.onNodeWithText(it.title).performClick()
            Assert.assertEquals(it,Engine.read(model.getApplication<TideApp>().prefs))
        }
        compose.onNodeWithText("AAudio").performClick()
        compose.onNode(isToggleable()).performClick()
        Assert.assertTrue(model.carLyrics)
        Assert.assertTrue(model.getApplication<TideApp>().prefs.getBoolean(CAR_KEY,false))
        capture("engine")
    }

    @Test fun previewKeepsFiveRowsAlignedAcrossFastLyricsAndSeeks() {
        val lines = List(18) { LyricLine(it * 220L, "旋律第${it}行") }
        val lyrics = Lyrics(lines, "测试")
        val state = LyricState(model).apply { position.longValue = lines[2].start }
        compose.setContent {
            MaterialTheme(colorScheme = theme) {
                LyricPreview(lyrics, state, 4500L, 145.dp, false) {}
            }
        }
        fun center(index: Int) = compose.onNodeWithText(lines[index].text, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.center.y
        val anchor = center(2)
        compose.mainClock.autoAdvance = false
        try {
            val initial = center(3)
            fun thirdLineNode() = compose.onNodeWithText(lines[3].text, useUnmergedTree = true)
                .fetchSemanticsNode().id
            val original = thirdLineNode()
            fun advanceTo(index: Int, milliseconds: Long) {
                compose.runOnIdle {
                    state.position.longValue = lines[index].start
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(milliseconds)
                compose.waitForIdle()
            }
            advanceTo(3, 80L)
            val midway = center(3)
            Assert.assertTrue("行切换应连续移动 $initial → $midway → $anchor", midway < initial && midway > anchor)
            for (index in listOf(4,5,6,12,2)) {
                advanceTo(index, 204L)
                Assert.assertEquals("密集时间戳和跳转后当前行应归位", anchor, center(index), 2f)
                if (index == 4) Assert.assertEquals("相邻换行应复用仍可见的文本节点", original, thirdLineNode())
                (index-2..index+2).forEach { compose.onNodeWithText(lines[it].text).assertIsDisplayed() }
            }
            for (index in listOf(lines.lastIndex, 0)) {
                advanceTo(index, 204L)
                val edge = if (index == 0) lines.take(5) else lines.takeLast(5)
                edge.forEach { compose.onNodeWithText(it.text).assertIsDisplayed() }
                Assert.assertEquals(anchor, center(lines.indexOf(edge[2])), 2f)
            }
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun shortLyricsAreCenteredEvenWithoutTimestamps() {
        val state = LyricState(model)
        val rows = List(4) { LyricLine(-1L, "短歌词第${it}句") }
        val count = mutableStateOf(1)
        compose.setContent {
            MaterialTheme(colorScheme = theme) {
                LyricPreview(Lyrics(rows.take(count.value), "测试"), state, 4500L, 170.dp, false) {}
            }
        }
        for (size in 1..4) {
            compose.runOnIdle { count.value = size }
            fun center(i: Int) = compose.onNodeWithText(rows[i].text, useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot.center.y
            val middle = compose.onNode(hasClickAction()).fetchSemanticsNode().boundsInRoot.center.y
            Assert.assertEquals(middle, (center(0) + center(size - 1)) / 2, 2f)
        }
    }

    @Test fun fullLyricsFollowTheLatestLineAcrossWrapsSeeksAndTaps() {
        val lines = List(50) { LyricLine(it * 1000L, if (it == 7) "第七行\n换行" else "测试行 $it") }
        val lyrics = Lyrics(lines, "测试")
        val clock = mutableStateOf(lines[6].start)
        var seek = -1L
        compose.setContent {
            MaterialTheme(colorScheme = theme) {
                LyricLines(lyrics, clock, 50000L, Modifier.fillMaxSize(), 0, 0) {
                    seek = it
                    clock.value = it
                }
            }
        }
        fun row(index: Int) = compose.onNodeWithText(lines[index].text)
        fun top(index: Int) = row(index).assertIsDisplayed().assertIsSelected()
            .fetchSemanticsNode().boundsInRoot.top
        val anchor = top(6)
        compose.mainClock.autoAdvance = false
        try {
            fun advanceTo(index: Int, milliseconds: Long) {
                compose.runOnIdle {
                    clock.value = lines[index].start
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(milliseconds)
                compose.waitForIdle()
            }
            advanceTo(7, 400)
            Assert.assertEquals(anchor, top(7), 2f)
            row(6).assertIsNotSelected()
            advanceTo(8, 80)
            advanceTo(32, 400)
            Assert.assertEquals(anchor, top(32), 2f)
            row(33).performClick()
            // With the test clock paused, publish the tap's state write before
            // advancing the animation, just as for a playback timestamp above.
            compose.runOnIdle {
                Assert.assertEquals(lines[33].start, seek)
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            Assert.assertEquals(anchor, top(33), 2f)
            row(32).assertIsNotSelected()
            advanceTo(6, 400)
            Assert.assertEquals(anchor, top(6), 2f)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun longLyricViewportAndWrapping() {
        val song = Entry("s","海的另一边","潮汐乐队","海边",cover(),240000,true,"FLAC","Audio",1)
        model.api = Emby(Account("https://music.example.org","River","2","other","device"))
        val sentence = "沿着海岸走过漫长的夜晚，直到第一缕晨光越过远处山脊，落在你的肩上"
        val lyrics = Lyrics(listOf(LyricLine(0,"风从远方来"),LyricLine(2000,sentence),
            LyricLine(9000,"黎明之前"), LyricLine(12000,"我们等一场雨"),LyricLine(18000,"让天空再蓝一些")), "音乐服")
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        var clock = 2300L
        model.player = object : androidx.media3.common.ForwardingPlayer(player) {
            override fun getCurrentPosition() = clock
        }
        model.lyricsCache.put("${model.api!!.account.keyId}|s",lyrics)
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        settle()
        fun layout(): androidx.compose.ui.text.TextLayoutResult {
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(sentence,useUnmergedTree = true).performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        val first = layout()
        Assert.assertFalse(first.isLineEllipsized(0))
        Assert.assertEquals(sentence.length,first.getLineEnd(0))
        fun left() = compose.onNodeWithText(sentence,useUnmergedTree = true).getUnclippedBoundsInRoot().left.value
        val initial = left()
        compose.runOnIdle { clock = 8750 }
        compose.mainClock.advanceTimeBy(500)
        settle()
        Assert.assertTrue("Long preview should pan from $initial to ${left()}",left() < initial-30f)
        capture("long")
        compose.onNodeWithText("黎明之前").performClick()
        settle()
        val full = layout()
        Assert.assertTrue(full.lineCount > 1)
        Assert.assertTrue(full.getLineBaseline(1) - full.getLineBaseline(0) >= with(compose.density) { 39.dp.toPx() })
        Assert.assertEquals(sentence.length,full.getLineEnd(full.lineCount-1))
        capture("wrap")
        compose.runOnIdle { player.release() }
    }

    @Test fun aboutShowsInstalledVersionAndOpensRepository() {
        val activity = compose.activity
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        compose.setContent { MaterialTheme(colorScheme = theme) {
            Column(Modifier.verticalScroll(rememberScrollState())) { Preferences(model) {} }
        } }
        compose.onNodeWithText("关于潮音").performScrollTo().performClick()
        compose.onNodeWithText("潮音").assertIsDisplayed()
        compose.onNodeWithText(if (version.isNullOrBlank()) "版本未知" else "当前版本 $version").assertIsDisplayed()
        compose.onNodeWithText("GitHub · Heasitation/EchoMusic").assertHasClickAction().performClick()
        compose.runOnIdle {
            val intent = Shadows.shadowOf(activity).nextStartedActivity
            Assert.assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
            Assert.assertEquals("https://github.com/Heasitation/EchoMusic", intent.dataString)
        }
        compose.onNode(hasText("关闭") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("GitHub · Heasitation/EchoMusic").assertDoesNotExist()
    }

    @Test fun repositoryLaunchHandlesMissingBrowserOrSystemRestriction() {
        Assert.assertFalse(openRepository { throw android.content.ActivityNotFoundException() })
        Assert.assertFalse(openRepository { throw SecurityException() })
    }

    @Test fun themePicker() {
        compose.setContent { MaterialTheme(colorScheme = paletteFor(model.palette).scheme) {
            Surface(Modifier.fillMaxSize(),color = Panel) {
                Column(Modifier.padding(top = 28.dp)) { Preferences(model) {} }
            }
        } }
        compose.onNodeWithText("暮紫").performClick()
        compose.onNodeWithText("512 MB").performClick()
        Assert.assertEquals(512,model.buffer.state.value.limitMb)
        compose.onNodeWithText("4 GB").performClick()
        settle()
        Assert.assertEquals(4096,model.buffer.state.value.limitMb)
        Assert.assertEquals(4096,QueueCache(ApplicationProvider.getApplicationContext<TideApp>()).settings.value.mb)
        capture("preferences")
    }

    @Test fun songGradeFollowsTheAudioTrackAndHidesForLossyFiles() {
        val base = Entry("42","Atmos","Band","Album",null,240000,false,"M4A","Audio",1)
        val song = androidx.compose.runtime.mutableStateOf(base.copy(
            signal = TrackSignal("ALAC",depth = 24,rate = 96000,channels = 2)))
        compose.setContent { MaterialTheme(colorScheme = theme) {
            SongRow(song.value,false,{},origin = "音乐库") {}
        } }
        compose.onNodeWithText("Hi-Res").assertIsDisplayed()
        compose.onNodeWithText("Band").assertIsDisplayed().assertHeightIsAtLeast(72.dp)
        compose.runOnIdle { song.value = base.copy(signal = TrackSignal("AAC",bitrate = 320000)) }
        compose.onNodeWithText("Hi-Res").assertDoesNotExist()
        compose.onNodeWithText("无损").assertDoesNotExist()
        compose.onNodeWithText("输入规格").assertDoesNotExist()
        compose.runOnIdle { song.value = base.copy(signal = TrackSignal("ALAC",depth = 16,rate = 44100,channels = 2)) }
        compose.onNodeWithText("CD").assertIsDisplayed()
        compose.runOnIdle { song.value = base.copy(signal = TrackSignal("FLAC",depth = 24,rate = 48000)) }
        compose.onNodeWithText("Hi-Fi").assertIsDisplayed()
        compose.onNodeWithText("CD").assertDoesNotExist()
        compose.runOnIdle { song.value = base.copy(signal = TrackSignal("EAC3",atmos = true), title = "长标题".repeat(30)) }
        compose.onNodeWithText("Atmos").assertIsDisplayed()
        compose.onNodeWithText("Band").assertIsDisplayed()
        compose.runOnIdle { song.value = base.copy(title = "未知音轨") }
        AudioGrade.entries.forEach { compose.onNodeWithText(it.badge).assertDoesNotExist() }
    }

    @Test fun qualityMarksFitLightAndDarkSurfacesWithLargeText() {
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density.density, 1.5f)) {
                Column(Modifier.width(320.dp)) {
                    for (scheme in listOf(theme, androidx.compose.material3.lightColorScheme())) {
                        MaterialTheme(colorScheme = scheme) {
                            Surface { Row { AudioGrade.entries.forEach { QualityMark(it) } } }
                        }
                    }
                }
            }
        }
        AudioGrade.entries.forEach { grade ->
            val marks = compose.onAllNodesWithText(grade.badge)
            marks.assertCountEquals(2)
            for (i in 0..1) marks[i].assertIsDisplayed()
        }
        capture("quality-marks")
    }

    @Test fun sparseAudioPathHidesUnavailableFields() {
        compose.setContent { MaterialTheme(colorScheme = theme) {
            Surface(Modifier.fillMaxSize(),color = Panel) {
                AudioPath(OutputInfo(stream = "AAC · 48 kHz",streamHz = 48000),null) {}
            }
        } }
        compose.onNodeWithText("AAC · 48 kHz").assertIsDisplayed()
        for (hidden in listOf("未知","等待音频输出","待检测","重采样","输出引擎","PCM 数据率","文件大小","原文件","解码器")) {
            compose.onNodeWithText(hidden,substring = true).assertDoesNotExist()
        }
    }

    @Test fun queueParameters() {
        val info = OutputInfo("FLAC · 96 kHz · 2180 kbps",
            outputDescription(android.media.AudioFormat.ENCODING_PCM_16BIT,48000,2), "蓝牙",96000,96000,48000,
            streamGrade = AudioGrade.HI_RES)
        var clicked = false
        compose.setContent { MaterialTheme(colorScheme = theme) {
            Surface(modifier = Modifier.fillMaxSize(),color = Panel) {
                Column(Modifier.padding(top = 50.dp)) { QueueOutput(info,"32.50 MB") { clicked = true } }
            }
        } }
        compose.onNodeWithText("Hi-Res").assertIsDisplayed()
        compose.onNodeWithText("32.50 MB").assertIsDisplayed()
        compose.onNodeWithText("PCM 16 bit · 48 kHz · 立体声").assertIsDisplayed()
        compose.onNodeWithText("蓝牙").assertIsDisplayed()
        compose.onNodeWithText("重采样  96 kHz → 48 kHz").assertIsDisplayed()
        compose.onNodeWithText("输出参数").performClick()
        Assert.assertTrue(clicked)
        capture("outputs")
    }

    @Test fun remotePlaybackQualityUsesRealTargets() {
        val account = Account("https://music.example.org","River","2","other","device")
        model.api = Emby(account)
        val song = Entry("42","夏日回声","潮汐乐队","海边",null,240000,false,"FLAC","Audio",1)
        model.current = song
        model.trackIndex = 1
        model.queue = listOf(song.copy(id = "41"),song)
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        var prepared = 0
        fun waitForQueue(count: Int) = compose.waitUntil(6000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            prepared == count
        }
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun getCurrentPosition() = 81234L
            override fun prepare() { prepared++ } // inspect the Media3 queue before any network access
        }
        try {
            compose.setContent { MaterialTheme(colorScheme = theme) { Column { QualityOptions(model) {} } } }
            compose.onNodeWithText("无损直放 · FLAC").performClick()
            waitForQueue(1)
            Assert.assertEquals("true",actual.currentMediaItem!!.localConfiguration!!.uri.getQueryParameter("Static"))
            compose.onNodeWithText("高品质 · AAC 256 kbps").performClick()
            waitForQueue(2)
            Assert.assertEquals(1,actual.currentMediaItemIndex)
            Assert.assertEquals(81234L,actual.currentPosition)
            Assert.assertFalse(actual.playWhenReady)
            for (index in 0..1) {
                val uri = actual.getMediaItemAt(index).localConfiguration!!.uri
                Assert.assertEquals("256000",uri.getQueryParameter("AudioBitRate"))
            }
            compose.runOnIdle { model.api = Emby(account.copy(canTranscodeAudio = false)) }
            compose.onNodeWithText("高品质 · AAC 256 kbps").assertDoesNotExist()
            compose.onNodeWithText("自动 · 原音优先").performClick()
            waitForQueue(3)
            Assert.assertEquals("universal",actual.currentMediaItem!!.localConfiguration!!.uri.lastPathSegment)
        } finally {
            model.player = null
            actual.release()
        }
    }

    private fun sheetBack() {
        compose.runOnIdle {
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog
            dialog.onBackPressedDispatcher.onBackPressed()
        }
        settle()
    }

    @Test fun playerMenusReturnToTheirCallerAndKeepQueuePosition() {
        model.userLists = UserLists(File(compose.activity.cacheDir,"menu-test")) {
            javax.crypto.spec.SecretKeySpec(ByteArray(32) { 4 },"AES")
        }
        kotlinx.coroutines.runBlocking { model.userLists.load() }
        model.api = Emby(Account("https://music.example.org","River","2","other","device"))
        val song = Entry("1","测试曲目","歌手","专辑",null,240000,false,"FLAC","Audio",1)
        model.current = song
        model.queue = List(40) { song.copy(id = "$it", title = "队列歌曲 $it") }
        model.lyricsCache.put("${model.api!!.account.keyId}|1",Lyrics(emptyList(),"测试",true))
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        compose.onNodeWithContentDescription("更多").performClick()
        compose.onNodeWithText("播放队列").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(18)
        compose.onNodeWithContentDescription("播放音质").performClick()
        compose.onNodeWithContentDescription("返回播放队列").assertIsDisplayed()
        sheetBack()
        compose.onNodeWithText("队列歌曲 18").assertIsDisplayed()
        compose.onNodeWithText("输出参数").performClick()
        compose.onNodeWithText("音频路径").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回播放队列").performClick()
        compose.onNodeWithText("队列歌曲 18").assertIsDisplayed()
        sheetBack()
        compose.onNodeWithText("播放音质").performClick()
        compose.onNodeWithContentDescription("返回更多").performClick()
        compose.onNodeWithText("定时停止").performClick()
        sheetBack()
        compose.onNodeWithText("添加到歌单").performClick()
        compose.onNodeWithText("新建歌单").performClick()
        compose.onNodeWithText("歌单名称").assertIsDisplayed()
        sheetBack()
        compose.onNodeWithText("歌单名称").assertDoesNotExist()
        sheetBack()
        compose.onNodeWithText("定时停止").assertIsDisplayed()
        sheetBack()
        compose.onNodeWithText("定时停止").assertDoesNotExist()
        compose.onNodeWithContentDescription("更多").assertIsDisplayed()
        compose.onNodeWithContentDescription("展开播放队列和音频详情").performClick()
        compose.onNodeWithText("播放队列 · 40").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回更多").assertDoesNotExist()
    }

    @Test fun localTrackHidesRemoteQualityAcrossSheets() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val phone = localSource(app)
        val server = Emby(Account("https://music.example.org","River","2","other","device"))
        model.api = combine(listOf(server,phone))
        val item = Entry("42","夏日回声","潮汐乐队","海边",cover(),240000,false,"FLAC","Audio",1)
        val song = phone.scoped(item)
        model.current = song
        model.queue = listOf(song,server.scoped(item.copy(artwork = null)))
        Assert.assertTrue(model.supportsQuality(server.scoped(item.copy(artwork = null))))
        Assert.assertFalse(model.supportsQuality())
        model.changeQuality(128000)
        Assert.assertEquals(0,model.quality)
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        compose.onNodeWithContentDescription("更多").performClick()
        compose.onNodeWithText("播放音质").assertDoesNotExist()
        compose.onNodeWithText("下载原曲").assertDoesNotExist()
        compose.onNodeWithText("播放队列").performClick()
        compose.onNodeWithText("输出参数").assertIsDisplayed()
        compose.onNodeWithContentDescription("播放音质").assertDoesNotExist()
    }

    @Test fun miniTransportAndOptionalSwipe() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        model.api = localSource(app)
        val song = Entry("42","夏日回声","潮汐乐队","海边",cover(),240000,false,"FLAC","Audio",1)
        val songs = listOf(song,song.copy(id="43",title="月光海岸",artwork=cover(1)),song.copy(id="44",title="晚风来信",artwork=cover(2)))
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        var previous = 0
        var next = 0
        var running = true
        val media = model.api!!.media(song,0)
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun getCurrentMediaItem() = media
            override fun getMediaItemCount() = 3
            override fun hasPreviousMediaItem() = true
            override fun hasNextMediaItem() = true
            override fun seekToPreviousMediaItem() { previous++ }
            override fun seekToNextMediaItem() { next++ }
            override fun isPlaying() = running
            override fun getPlayWhenReady() = running
            override fun getCurrentPosition() = 80000L
            override fun getPlaybackState() = androidx.media3.common.Player.STATE_BUFFERING
            override fun getBufferedPosition(): Long = error("本地迷你播放器不应读取网络缓冲进度")
        }
        model.onEvents(model.player!!,androidx.media3.common.Player.Events(androidx.media3.common.FlagSet.Builder().build()))
        compose.setContent { MaterialTheme(colorScheme = theme) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.LocalIndication provides TouchPulse) {
                Surface(Modifier.fillMaxSize(),color = Panel) {
                    Column(Modifier.fillMaxSize().padding(top = 36.dp)) {
                        Line("潮音",30,bold = true,modifier = Modifier.padding(start = 20.dp,bottom = 16.dp))
                        Daily(model,songs.reversed())
                        Picks(model,Discovery(picks = songs,reason = "根据最近播放和常听艺人")) {}
                        Spacer(Modifier.weight(1f))
                        MiniPlayer(model,song)
                        GlassNav(0) {}
                    }
                }
            }
        } }
        settle()
        compose.onNodeWithText("根据最近播放和常听艺人").assertDoesNotExist()
        compose.onAllNodesWithContentDescription("正在播放",useUnmergedTree = true).onLast().assertIsDisplayed()
        compose.onNodeWithContentDescription("暂停").assertIsDisplayed()
        compose.onNode(hasStateDescription("缓冲中")).assertDoesNotExist()
        capture("mini-controls")
        if (System.getenv("ECHO_CONTROLS") == "1") {
            val folder = File("build/preview71").apply { mkdirs() }
            val view = compose.activity.window.decorView
            val frame = Bitmap.createBitmap(view.width/2,view.height/2,Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(frame).apply { scale(.5f,.5f) }
            compose.mainClock.autoAdvance = false
            try {
                for (step in 0 until 92) {
                    if (step == 31 || step == 58) compose.runOnUiThread {
                        running = !running
                        model.onEvents(model.player!!,androidx.media3.common.Player.Events(androidx.media3.common.FlagSet.Builder().build()))
                    }
                    compose.mainClock.advanceTimeBy(32)
                    compose.runOnUiThread { view.draw(canvas) }
                    File(folder,"%03d.jpg".format(step)).outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG,96,it) }
                }
            } finally {
                compose.mainClock.autoAdvance = true
                frame.recycle()
            }
        }
        val title = compose.onAllNodesWithText(song.title,useUnmergedTree = true).onLast()
        title.performTouchInput { swipe(center,center.copy(x = center.x-96.dp.toPx()),260) }
        title.performTouchInput { swipe(center,center.copy(x = center.x+96.dp.toPx()),260) }
        Assert.assertEquals(1,next)
        Assert.assertEquals(1,previous)
        Assert.assertFalse(model.expanded)
        compose.runOnIdle { model.enableSwipe(false) }
        Assert.assertFalse(MusicModel(app).swipeTracks)
        title.performTouchInput { swipe(center,center.copy(x = center.x-96.dp.toPx()),260) }
        Assert.assertEquals(1,next)
        compose.onNodeWithContentDescription("上一首").performClick()
        Assert.assertEquals(2,previous)
        compose.runOnIdle { actual.release() }
    }

    @Test fun progressShowsBufferedEndpointAndKeepsSeeking() {
        val song = Entry("99","夏日回声","潮汐乐队","海边",cover(),200000,false,"FLAC","Audio",1)
        model.api = Emby(Account("https://music.example.org","River","2","other","device"))
        model.lyricsCache.put("${model.api!!.account.keyId}|99",LyricParser.text(
            "[00:00]海风吹过窗台\n[00:50]暮色在海面铺开\n[01:00]你把夏天写成信\n[01:10]随潮水寄来\n[01:20]每一朵浪花的回音","测试")!!)
        var position = 50000L
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        val media = model.api!!.media(song,0)
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun getCurrentMediaItem() = media
            override fun getDuration() = 200000L
            override fun getPlaybackState() = androidx.media3.common.Player.STATE_BUFFERING
            override fun getPlayWhenReady() = true
            override fun getCurrentPosition() = position
            override fun getBufferedPosition() = 120000L
            override fun seekTo(positionMs: Long) { position = positionMs }
        }
        model.playing = true
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        settle()
        val bar = compose.onNodeWithContentDescription("播放进度")
        bar.assert(hasStateDescription("缓冲中，已播放 25%，已缓冲至 60%"))
        capture("buffered-track")
        bar.performTouchInput {
            down(center)
            moveTo(center.copy(x = width * .9f),delayMillis = 150L)
            cancel()
        }
        Assert.assertEquals(50000L,position)
        bar.assert(hasStateDescription("缓冲中，已播放 25%，已缓冲至 60%"))
        bar.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(.75f) }
        Assert.assertEquals(150000L,position)
        bar.assert(hasStateDescription("缓冲中，已播放 75%"))
        compose.runOnIdle { actual.release() }
    }

    @Test fun mixedQueueDropsNetworkBufferWhenSwitchingToLocalAndSeeking() {
        val phone = localSource(ApplicationProvider.getApplicationContext<TideApp>())
        val server = Emby(Account("https://music.example.org","River","2","other","device"))
        val sources = combine(listOf(server, phone))
        model.api = sources
        val song = Entry("42","海边","潮汐乐队","夏日",null,200000,false,"FLAC","Audio",1)
        val remote = server.scoped(song)
        val local = phone.scoped(song)
        model.current = remote
        var media = sources.media(remote,0)
        var position = 50000L
        var buffered = 120000L
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun getCurrentMediaItem() = media
            override fun getDuration() = 200000L
            override fun getPlaybackState() = androidx.media3.common.Player.STATE_BUFFERING
            override fun getPlayWhenReady() = true
            override fun getCurrentPosition() = position
            override fun getBufferedPosition(): Long {
                check(media.mediaId == remote.id)
                return buffered
            }
            override fun seekTo(positionMs: Long) { position = positionMs }
        }
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,model.current!!) } } }
        val bar = compose.onNodeWithContentDescription("播放进度")
        bar.assert(hasStateDescription("缓冲中，已播放 25%，已缓冲至 60%"))
        compose.runOnIdle {
            media = sources.media(local,0)
            model.current = local
        }
        bar.assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsProperties.StateDescription))
        bar.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(.75f) }
        Assert.assertEquals(150000L,position)
        bar.assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsProperties.StateDescription))
        capture("local-track")
        compose.runOnIdle {
            buffered = androidx.media3.common.C.TIME_UNSET
            media = sources.media(remote,0)
            model.current = remote
        }
        bar.assert(hasStateDescription("缓冲中，已播放 75%"))
        compose.runOnIdle { actual.release() }
    }

    @Test fun reviewExternalListBeforeSavingAndShowMisses() {
        val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 8 },"AES")
        val store = UserLists(File(compose.activity.cacheDir,"external-playlist")) { key }
        model.userLists = store
        kotlinx.coroutines.runBlocking { store.load() }
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val start = request.requestUrl!!.queryParameter("StartIndex")?.toInt() ?: 0
                    val rows = if (start == 0)
                        """{"Id":"audio1","Name":"星海","Artists":["云"],"Type":"Audio","Container":"flac"}"""
                    else ""
                    return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":1}""")
                }
            }
            model.api = Emby(Account(web.url("/music").toString(),"demo","user","test","device"))
            compose.setContent { MaterialTheme(colorScheme = theme) { UserListSheet(model,emptyList(),{}) } }
            compose.onNodeWithText("导入外部歌单").performClick()
            compose.onNodeWithText("新歌单名称").performTextInput("外部精选")
            compose.onNodeWithText("粘贴曲目列表").performTextInput("星海 - 云\n失落 - 路\n星海 - 云")
            compose.onNodeWithText("开始匹配").performClick()
            compose.waitUntil(10000) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                compose.onAllNodesWithText("匹配 1 首").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("匹配 1 首").assertIsDisplayed()
            compose.onNodeWithText("未导入 2").performClick()
            compose.onNodeWithText("曲库中没有这首歌").assertIsDisplayed()
            compose.onNodeWithText("重复曲目").assertIsDisplayed()
            captureSheet("external-preview")
            sheetBack()
            compose.onNodeWithText("匹配 1 首").assertIsDisplayed()
            compose.onNodeWithText("曲库中没有这首歌").assertIsDisplayed()
            Assert.assertTrue(store.lists.isEmpty())
            compose.onNodeWithText("确认导入 1 首").performClick()
            settle()
            Assert.assertEquals("星海",store.lists.single().entries.single().title)
        }
    }

    @Test fun createAndImportCustomList() {
        val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 3 },"AES")
        val store = UserLists(File(compose.activity.cacheDir,"playlists-test")) { key }
        model.userLists = store
        kotlinx.coroutines.runBlocking { store.load() }
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        model.api = localSource(app)
        val song = Entry("1","夏日回声","潮汐乐队","海边",cover(),200000,false,"FLAC","Audio",1)
        val entries = listOf(song,song.copy(id="2",title="月光海岸",artwork=cover(1)))
        model.page(Query(Kind.ALL)).apply { items = entries; busy = true }
        compose.setContent { MaterialTheme(colorScheme = theme) { UserListSheet(model,emptyList(),{}) } }
        compose.onNodeWithText("新建歌单").performClick()
        compose.onNodeWithText("歌单名称").performTextInput("通勤路上")
        compose.onNodeWithText("创建").performClick()
        settle()
        compose.onNodeWithText("导入音乐").performClick()
        settle()
        captureSheet("import-loaded")
        checkLetterRail()
        compose.onNodeWithText(song.title).performClick()
        compose.onNodeWithText("月光海岸").performClick()
        captureSheet("list-import")
        compose.onNodeWithText("导入 2 首").performClick()
        settle()
        compose.onNodeWithText("播放全部 · 2").assertIsDisplayed()
        checkLetterRail()
        captureSheet("list-detail")
        compose.onNodeWithContentDescription("按添加顺序").performClick()
        compose.onNodeWithContentDescription("首字母索引").assertDoesNotExist()
        compose.onNodeWithContentDescription("按首字母排序").performClick()
        settle()
        checkLetterRail()
        Assert.assertEquals("通勤路上",store.lists.single().name)
        compose.onAllNodesWithContentDescription("从歌单移除").onLast().performClick()
        settle()
        compose.onNodeWithText("播放全部 · 1").assertIsDisplayed()
    }

    @Test fun fullPlayerTitleSwipeAndFlatCorners() {
        model.api = localSource(ApplicationProvider.getApplicationContext())
        val song = Entry("42","夏日回声","潮汐乐队","海边",cover(),240000,false,"FLAC","Audio",1)
        val actual = androidx.media3.exoplayer.ExoPlayer.Builder(compose.activity).build()
        var previous = 0
        var next = 0
        model.player = object : androidx.media3.common.ForwardingPlayer(actual) {
            override fun getMediaItemCount() = 3
            override fun hasPreviousMediaItem() = true
            override fun hasNextMediaItem() = true
            override fun seekToPreviousMediaItem() { previous++ }
            override fun seekToNextMediaItem() { next++ }
        }
        compose.setContent { MaterialTheme(colorScheme = theme) { Surface { FullPlayer(model,song) } } }
        settle()
        val bitmap = compose.runOnIdle { compose.activity.window.decorView.drawToBitmap() }
        // Allow one step of gradient dithering per RGB channel at each edge.
        for (x in listOf(0,bitmap.width-1)) {
            val edge = bitmap.getPixel(x,0)
            val mid = bitmap.getPixel(bitmap.width/2,0)
            for (shift in listOf(0,8,16,24)) {
                Assert.assertTrue(kotlin.math.abs(((edge ushr shift) and 255) - ((mid ushr shift) and 255)) <= 1)
            }
        }
        compose.onNodeWithText(song.title).performTouchInput { swipe(center,center.copy(x = center.x-96.dp.toPx()),260) }
        compose.onNodeWithText(song.artist).performTouchInput { swipe(center,center.copy(x = center.x+96.dp.toPx()),260) }
        Assert.assertEquals(1,next)
        Assert.assertEquals(1,previous)
        compose.runOnIdle { actual.release() }
    }

    @Test fun recommendationsSnapOneColumn() {
        val songs = (1..9).map { Entry("$it","测试单曲 $it","艺人","",null,123000,false,"","Audio",0) }
        compose.setContent { MaterialTheme(colorScheme = theme) {
            Column(Modifier.fillMaxSize()) { Picks(model,Discovery(picks = songs)) {} }
        } }
        val start = compose.onNodeWithText("测试单曲 1").fetchSemanticsNode().boundsInRoot.left
        compose.onRoot().performTouchInput {
            swipe(center.copy(x = width*.90f,y = height*.20f),center.copy(x = width*.16f,y = height*.20f),260)
        }
        settle()
        val next = compose.onNodeWithText("测试单曲 4").fetchSemanticsNode().boundsInRoot.left
        Assert.assertEquals(start,next,2f)
    }

    @Test fun audioSignalPath() {
        val info = OutputInfo("FLAC · 96 kHz · 2 声道 · 2180 kbps",
            outputDescription(android.media.AudioFormat.ENCODING_PCM_16BIT,48000,2), "蓝牙",96000,96000,48000,
            "PCM 24 bit · 96 kHz · 立体声","c2.android.flac.decoder","2180 kbps","1536 kbps","9600 帧 · 200 ms","蓝牙耳机",
            engine = "AudioTrack", fallback = "Direct PCM · 设备未授予独占输出")
        compose.setContent { MaterialTheme(colorScheme = paletteFor(1).scheme) {
            Surface(Modifier.fillMaxSize(),color = Panel) {
                Column(Modifier.padding(top = 42.dp)) { AudioPath(info,"FLAC · 24 bit · 96 kHz · 2180 kbps","56.25 MB") {} }
            }
        } }
        compose.onNodeWithText("96 kHz → 48 kHz").assertIsDisplayed()
        compose.onNodeWithText("重采样").assertIsDisplayed()
        compose.onNodeWithText("56.25 MB").assertIsDisplayed()
        compose.onNodeWithText("实际输入").assertIsDisplayed()
        compose.onNodeWithText(info.stream).assertIsDisplayed()
        compose.onNodeWithText(info.decoded).assertIsDisplayed()
        capture("audio-path")
        for (value in listOf("生效引擎","AudioTrack","已回退",info.fallback,"PCM 数据率","1536 kbps")) {
            compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun reversingAnUnfinishedTransitionOnlyExposesTheTopLayer() {
        val child = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            PageTurn(child.value,if (child.value) 1 else 0) { detail ->
                androidx.compose.material3.Button(onClick = { child.value = !detail }) {
                    androidx.compose.material3.Text(if (detail) "返回列表" else "打开详情")
                }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("打开详情").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithText("打开详情").assertDoesNotExist()
            compose.onNodeWithText("返回列表").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithText("返回列表").assertDoesNotExist()
            compose.onNodeWithText("打开详情").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText("打开详情").assertIsDisplayed()
    }

    @Test fun tabPathsAndBackAreIndependent() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        model.api = localSource(app)
        compose.setContent { MaterialTheme(colorScheme = theme) { Browse(model) } }
        compose.onNodeWithText("音乐库").performClick()
        compose.onNodeWithText("本地音乐").performClick()
        compose.onNodeWithText("我的").performClick()
        compose.onNodeWithText("播放历史").performClick()
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        compose.onNodeWithText("音乐库").performClick()
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        compose.onNodeWithText("搜索歌曲").assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("搜索歌曲").assertIsDisplayed()
        compose.onNodeWithText("我的").performClick()
        compose.onNodeWithText("播放历史").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("我喜欢的音乐").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").assertDoesNotExist()
    }

    @Test fun libraryLocalShortcut() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        val local = localSource(app)
        model.api = combine(listOf(local))
        compose.setContent { MaterialTheme(colorScheme = paletteFor(1).scheme) {
            Surface(Modifier.fillMaxSize()) { Browse(model) }
        } }
        compose.onNodeWithText("音乐库").performClick()
        compose.onNodeWithText("本地音乐").assertIsDisplayed()
        capture("library")
        compose.onNodeWithText("本地音乐").performClick()
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        Assert.assertEquals(SourceMode.ALL,model.api!!.account.mode)
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle { model.api = local }
        compose.onNodeWithText("本地音乐").assertIsDisplayed()
    }

    @Test fun serviceStartsAndStops() {
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        service.destroy()
    }
}
