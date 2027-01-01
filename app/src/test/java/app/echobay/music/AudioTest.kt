package app.echobay.music

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import java.time.Duration
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioTest {
    private fun sample(bits: Int): Buffer {
        val stride = bits / 8
        val rate = if (bits == 24) 96000 else 44100
        val frames = rate * 3
        val wav = Buffer().writeUtf8("RIFF").writeIntLe(36 + frames * stride).writeUtf8("WAVE")
            .writeUtf8("fmt ").writeIntLe(16).writeShortLe(1).writeShortLe(1)
            .writeIntLe(rate).writeIntLe(rate * stride).writeShortLe(stride).writeShortLe(bits)
            .writeUtf8("data").writeIntLe(frames * stride)
        repeat(frames) { frame ->
            if (bits == 24) wav.writeByte(1)
            wav.writeShortLe((600 * sin(frame * 2 * Math.PI * 440 / rate)).toInt())
        }
        return wav
    }

    @Test fun streamMeasurementsDoNotConfusePeakAverageAndDownloadRate() {
        val aac = androidx.media3.common.Format.Builder().setSampleMimeType("audio/mp4a-latm")
            .setChannelCount(2).setSampleRate(48000).setPeakBitrate(320000).build()
        assertEquals("峰值 320 kbps",streamSignal(aac,0,60000).bitrate)
        assertEquals("约 192 kbps",streamSignal(aac,1440000,60000).bitrate)
        assertEquals("256 kbps",streamSignal(aac.buildUpon().setAverageBitrate(256000).build(),1440000,60000).bitrate)
        val header = ByteArray(42)
        "fLaC".toByteArray().copyInto(header)
        header[7] = 34
        java.nio.ByteBuffer.wrap(header).putInt(18,(96000 shl 12) or (1 shl 9) or (23 shl 4))
        val flac = androidx.media3.common.Format.Builder().setSampleMimeType("audio/flac")
            .setInitializationData(listOf(header)).build()
        assertEquals(AudioGrade.HI_RES,streamSignal(flac,0,0).grade)
        assertNull(streamSignal(aac,0,0).grade)
        assertEquals("FLAC · 24 bit · 96 kHz · 立体声",streamDescription(flac))
        assertEquals("FLAC",streamDescription(flac.buildUpon().setInitializationData(listOf(ByteArray(4))).build()))
    }

    @Test fun atmosPathRequiresRealStreamAndTrackEvidence() {
        fun input(mime: String) = streamSignal(androidx.media3.common.Format.Builder()
            .setSampleMimeType(mime).setChannelCount(8).setSampleRate(48000).build(),0,0)
        val joc = input("audio/eac3-joc")
        assertEquals(AudioGrade.ATMOS,joc.grade)
        assertNull(input("audio/eac3").grade)
        assertNull(input("audio/true-hd").grade)
        assertTrue(atmosPath(joc.grade,android.media.AudioFormat.ENCODING_PCM_FLOAT).contains("无法确认"))
        assertTrue(atmosPath(null,android.media.AudioFormat.ENCODING_PCM_FLOAT).isEmpty())
        assertTrue(atmosPath(joc.grade,android.media.AudioFormat.ENCODING_E_AC3).contains("兼容"))
        assertEquals("E-AC-3 JOC · 48 kHz · 6 声道",outputDescription(android.media.AudioFormat.ENCODING_E_AC3_JOC,48000,6))
        assertNull(pcmRate(android.media.AudioFormat.ENCODING_E_AC3_JOC,48000,6))
    }

    @Test fun automaticOriginalKeepsSpatialAndHighResolutionMusic() {
        val api = Emby(Account("https://music.example.org","River","2","other","device"))
        val song = Entry("id","Test","Tide","",null,3000L,false,"M4A","Audio",1,
            signal = TrackSignal("EAC3",channels = 6,atmos = true))
        val item = api.media(song,AUTO_QUALITY)
        assertEquals("true",item.localConfiguration!!.uri.getQueryParameter("Static"))
        assertTrue(item.mediaMetadata.extras!!.getBoolean("autoOriginal"))
        assertFalse(api.media(song,DIRECT_QUALITY).mediaMetadata.extras!!.getBoolean("autoOriginal"))
        assertEquals("320000",api.media(song,320000).localConfiguration!!.uri.getQueryParameter("AudioBitRate"))
        assertEquals(AudioGrade.ATMOS,item.entry().signal.grade)
        assertTrue(song.copy(format = "FLAC",signal = TrackSignal("FLAC",depth = 24,rate = 96000)).preferOriginal())
        assertFalse(song.copy(format = "STRM").preferOriginal())
        assertFalse(song.copy(signal = TrackSignal("AAC")).preferOriginal())
        assertEquals(AUTO_QUALITY,api.account.copy(usePortal = true).playbackQuality(320000))
    }

    @Test fun sampleRateChangesAndUnknowns() {
        assertEquals("待检测",OutputInfo(streamHz = 48000).conversion)
        assertEquals("未检测到 · 44.1 kHz",OutputInfo(streamHz = 44100,decodedHz = 44100,outputHz = 44100).conversion)
        assertEquals("有 · 44.1 kHz → 48 kHz → 44.1 kHz",
            OutputInfo(streamHz = 44100,decodedHz = 48000,outputHz = 44100).conversion)
        assertEquals("1536 kbps",pcmRate(android.media.AudioFormat.ENCODING_PCM_16BIT,48000,2))
        assertNull(pcmRate(android.media.AudioFormat.ENCODING_INVALID,48000,2))
    }

    @Test fun carProjectsOnlyTheCurrentTimedLine() {
        val lyrics = Lyrics(listOf(LyricLine(500,"海风"), LyricLine(2000,"两行\n歌词")),"音乐服")
        assertNull(lyrics.carLine(0))
        assertEquals("海风",lyrics.carLine(1999))
        assertEquals("两行 歌词",lyrics.carLine(2000))
        assertNull(Lyrics(listOf(LyricLine(-1,"无时间")),"文本").carLine(2000))
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val source = ExoPlayer.Builder(app).build()
        val api = Emby(Account("https://music.example.org","River","2","other","device"))
        val song = Entry("id","晚风","Tide","",null,3000L,false,"WAV","Audio",1)
        val original = api.media(song,0)
        source.setMediaItem(original)
        var running = true
        val wrapped = object : androidx.media3.common.ForwardingPlayer(source) {
            override fun isPlaying() = running
        }
        val car = CarPlayer(wrapped)
        try {
            car.show("海风")
            assertEquals("海风",car.mediaMetadata.title)
            assertEquals("晚风",car.currentMediaItem?.mediaMetadata?.title)
            assertEquals("晚风",source.mediaMetadata.title)
            running = false
            car.show(null)
            assertEquals("晚风",car.mediaMetadata.title)
            running = true
            car.show("海风")
            source.setMediaItem(api.media(song.copy(id = "other",title = "清晨"),0))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("清晨",car.mediaMetadata.title)
        } finally { source.release() }
    }

    @Test fun transientServiceFailureRetriesTheSameDirectStream() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setHeader("Content-Type","audio/wav").setBody(sample(16)))
            val api = Emby(Account(server.url("/music").toString(),"listener","u","sample","phone"))
            val data = OkHttpDataSource.Factory(Network.streamClient { api.account })
            val player = ExoPlayer.Builder(app).setMediaSourceFactory(
                DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(PlaybackRetry())).build()
            val stats = PlaybackDiagnostics()
            // A single Robolectric idleFor can process PLAYING, BUFFERING and
            // PLAYING again. Assert on the exact batch that finished the retry.
            val monitor = PlaybackMonitor(stats)
            var firstStart: PlaybackSummary? = null
            player.addAnalyticsListener(object : AnalyticsListener by monitor {
                override fun onEvents(player: Player, events: AnalyticsListener.Events) {
                    monitor.onEvents(player,events)
                    if (firstStart == null && player.isPlaying) firstStart = stats.summary.value
                }
            })
            try {
                val track = Entry("a","Test","Tide","",null,3000,false,"WAV","Audio",1)
                player.setMediaItem(api.media(track,DIRECT_QUALITY))
                player.prepare()
                player.play()
                val main = shadowOf(Looper.getMainLooper())
                for (tick in 0..500) {
                    main.idleFor(Duration.ofMillis(20))
                    if (player.isPlaying || player.playerError != null) break
                    Thread.sleep(8)
                }
                assertNull(player.playerError)
                assertTrue(player.isPlaying)
                assertEquals(2,server.requestCount)
                val first = server.takeRequest()
                assertEquals("true",first.requestUrl!!.queryParameter("Static"))
                assertEquals(first.path,server.takeRequest().path)
                val atStart = checkNotNull(firstStart)
                assertEquals(1,atStart.starts.size)
                assertEquals(0,atStart.stalls)
                assertEquals(0,atStart.errors)
                assertEquals(0,stats.summary.value.errors)
            } finally { player.release() }
        }
    }

    // Reproducible transport fixture, not a hardware timing assertion. Alternate cold
    // and warm switches so player/JIT warmup does not always favor the same group.
    @Test fun measureSwitchToPlayingWithDelayedHeaders() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        MockWebServer().use { server ->
            server.start()
            val cache = QueueCache(app)
            cache.configure(BufferOptions(16,true))
            val api = Emby(Account(server.url("/music").toString(),"listener","u","sample","phone"))
            val player = ExoPlayer.Builder(app).setMediaSourceFactory(
                DefaultMediaSourceFactory(cache.playback { "bench" })).build()
            val main = shadowOf(Looper.getMainLooper())
            val cold = mutableListOf<Long>()
            val warm = mutableListOf<Long>()
            val wav = sample(16).readByteString()
            try {
                repeat(42) { n ->
                    val hit = n % 4 in 1..2
                    val item = api.media(Entry("$n","Test","Tide","",null,3000,false,"WAV","Audio",1),0)
                    cache.clear(null)
                    server.enqueue(MockResponse().setHeader("Content-Type","audio/wav")
                        .setHeadersDelay(80,java.util.concurrent.TimeUnit.MILLISECONDS)
                        .setBody(Buffer().write(wav)))
                    if (hit) kotlinx.coroutines.runBlocking {
                        val next = PendingAudio("s$n",item.localConfiguration!!.uri)
                        assertEquals(wav.size.toLong(),cache.warm("bench",next,512*1024L))
                    }
                    val start = System.nanoTime()
                    player.setMediaItem(item)
                    player.prepare()
                    player.play()
                    while (!player.isPlaying && player.playerError == null &&
                        System.nanoTime() - start < 5_000_000_000L) {
                        main.idleFor(Duration.ofMillis(5))
                        Thread.sleep(3)
                    }
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    assertNull(player.playerError)
                    assertTrue(player.isPlaying)
                    if (n >= 2) (if (hit) warm else cold).add(elapsed)
                }
                assertEquals(42,server.requestCount)
                assertEquals(20,cold.size)
                assertEquals(20,warm.size)
                println("Switch benchmark in ms, header delay 80 ms, n=20 per group: " +
                    "cold P95=${cold.sorted()[18]}, warm P95=${warm.sorted()[18]}")
            } finally {
                player.release()
                cache.clear(null)
            }
        }
    }

    @Test @Config(sdk = [30,35])
    fun changingRouteReleasesHighResolutionFallbackEvenWithIdenticalProfiles() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        val player = app.controls.player as ExoPlayer
        val profiles = OutputProfiles(app.prefs)
        val main = shadowOf(Looper.getMainLooper())
        val file = java.io.File.createTempFile("route", ".wav", app.cacheDir)
        val writes = java.util.concurrent.atomic.AtomicReference<AudioFormat>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { _, bytes, format ->
            if (bytes.isNotEmpty()) writes.set(format)
        }
        fun await(description: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (!done() && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                assertNull(player.playerError)
                Thread.yield()
            }
            assertTrue("$description, last write ${writes.get()}", done())
        }
        fun ready(encoding: Int) = player.playbackState == Player.STATE_READY &&
            writes.get()?.let { it.encoding == encoding && it.sampleRate == 96000 && it.channelCount == 1 } == true
        fun select(type: Int, route: OutputRoute) {
            ShadowAudioTrack.setRoutedDevice(AudioDeviceInfoBuilder.newBuilder().setType(type).build())
            // Drive the service's settings observer while playback is paused.
            profiles.save(route,OutputProfile(levelDb = -3))
            await("route $route") { app.output.route.value == route }
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        try {
            file.writeBytes(sample(24).readByteArray())
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)),1200L)
            player.prepare()
            await("original") { ready(AudioFormat.ENCODING_PCM_FLOAT) }
            select(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,OutputRoute.SPEAKER)
            assertTrue(app.output.recover())
            player.applyEngine(Engine.TRACK,true)
            await("compatibility") { ready(AudioFormat.ENCODING_PCM_16BIT) }
            assertFalse(app.output.recover())
            select(AudioDeviceInfo.TYPE_USB_DEVICE,OutputRoute.USB)
            await("restored") { ready(AudioFormat.ENCODING_PCM_FLOAT) }
            assertEquals(1200L,player.currentPosition)
            assertFalse(player.playWhenReady)
            assertEquals(OutputProfile(levelDb = -3).gain,player.volume,0.001f)
        } finally {
            ShadowAudioTrack.removeAudioDataListener(listener)
            ShadowAudioTrack.setRoutedDevice(null)
            service.destroy()
            file.delete()
        }
    }

    @Test @Config(sdk = [30,35])
    fun reusedMediaIdDoesNotCarryOutputIntoTheNextSession() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val output = app.output
        val player = ExoPlayer.Builder(app,output.renderers(app)).build()
        val main = shadowOf(Looper.getMainLooper())
        val files = listOf(24,16).map { bits ->
            java.io.File.createTempFile("audio", ".wav", app.cacheDir).apply {
                writeBytes(sample(bits).readByteArray())
            }
        }
        fun select(source: Int) {
            val extras = android.os.Bundle().apply { putString("session","source-$source") }
            val metadata = androidx.media3.common.MediaMetadata.Builder().setExtras(extras).build()
            player.setMediaItem(MediaItem.Builder().setMediaId("same").setMediaMetadata(metadata)
                .setUri(android.net.Uri.fromFile(files[source])).build())
            player.prepare()
        }
        fun awaitReady(hz: Int) {
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                assertNull(player.playerError)
                if (player.playbackState == Player.STATE_READY && output.snapshot().outputHz == hz) return
                Thread.yield()
            }
            fail("Expected $hz Hz, got " + output.snapshot())
        }
        output.attach(player)
        try {
            fun event(timeline: androidx.media3.common.Timeline) = AnalyticsListener.EventTime(
                0L,timeline,0,null,0L,player.currentTimeline,0,null,0L,0L)
            val analytics = org.robolectric.util.ReflectionHelpers.getField<AnalyticsListener>(output,"analytics")
            select(0)
            awaitReady(96000)
            val previous = player.currentTimeline
            analytics.onAudioDecoderInitialized(event(previous),"first",0L,0L)
            assertEquals("first",output.snapshot().decoder)
            assertEquals(AudioGrade.HI_RES,output.snapshot().streamGrade)
            select(1)
            // The current item has changed synchronously, but the application
            // looper has not dispatched the new renderer configuration yet.
            assertEquals(Player.STATE_BUFFERING,player.playbackState)
            assertEquals(OutputInfo(),output.snapshot("same"))
            output.rememberSize("source-0",12345L)
            awaitReady(44100)
            assertEquals(OutputInfo(),output.snapshot("same","source-0"))
            assertEquals("",output.snapshot().decoder)
            analytics.onAudioDecoderInitialized(event(player.currentTimeline),"second",0L,0L)
            analytics.onAudioDecoderReleased(event(previous),"second")
            assertEquals("second",output.snapshot().decoder)
            analytics.onAudioDecoderInitialized(event(previous),"late",0L,0L)
            val info = output.snapshot("same","source-1")
            assertEquals("second",info.decoder)
            assertEquals(44100,info.streamHz)
            assertEquals(44100,info.decodedHz)
            assertEquals(0L,info.streamBytes)
            assertNotEquals(AudioGrade.HI_RES,info.streamGrade)
            player.seekTo(1200L)
            assertEquals(info,output.snapshot("same","source-1"))
            assertFalse(player.playWhenReady)
        } finally {
            output.attach(null)
            player.release()
            files.forEach { it.delete() }
        }
    }

    @Test fun nativeUnavailableFallsBackToSystem() = playWav(Engine.AAUDIO)
    @Test fun directUnavailableFallsBackToSystem() = playWav(Engine.DIRECT)
    @Test fun exoplayerBuffersAudioFromUniversalEndpoint() = playWav(Engine.TRACK)
    @Test fun fixedRateWavReachesAudioTrack() = playWav(Engine.TRACK,48000)

    @Test fun packed24ReachesFloatOutput() = playWav(Engine.TRACK,bits = 24)
    @Test fun fixedRateStillResamples24BitAudio() = playWav(Engine.TRACK,48000,24)

    private fun playWav(engine: Engine, rate: Int = 0, bits: Int = 16) {
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav").setBody(sample(bits)))
        server.start()
        val api = Emby(Account(server.url("/music").toString(), "listener", "u", "sample", "phone"))
        val data = OkHttpDataSource.Factory(Network.streamClient { api.account })
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        app.output.profile = OutputProfile(engine,bufferMs = if (rate > 0) 120 else 0,rateHz = rate)
        val player = ExoPlayer.Builder(app, app.output.renderers(app)).setMediaSourceFactory(DefaultMediaSourceFactory(data)).build()
        player.applyEngine(engine,false)
        app.output.attach(player)
        try {
            val item = Entry("123", "Test", "Tide", "", null, 3000L, false, "WAV", "Audio", 1)
            player.setMediaItem(api.media(item, 0))
            player.prepare()
            val main = shadowOf(Looper.getMainLooper())
            for (tick in 0 until 250) {
                main.idleFor(Duration.ofMillis(20))
                if ((player.playbackState == Player.STATE_READY && player.bufferedPosition > 0) || player.playerError != null) break
                Thread.sleep(10)
            }
            assertNull(player.playerError)
            assertEquals(Player.STATE_READY, player.playbackState)
            assertEquals(3000L, player.duration)
            assertTrue(player.bufferedPosition > 0)
            player.play()
            for (i in 0..100) {
                main.idleFor(Duration.ofMillis(10))
                if (app.output.snapshot().output.isNotEmpty()) break
                Thread.sleep(8)
            }
            assertTrue(app.output.snapshot("different-track").output.isEmpty())
            val info = app.output.snapshot()
            val inputHz = if (bits == 24) 96000 else 44100
            assertTrue(info.toString(), info.stream.contains(if (bits == 24) "96 kHz" else "44.1 kHz"))
            if (bits == 24) assertEquals(AudioGrade.HI_RES,info.streamGrade)
            val floating = bits == 24 && rate == 0
            assertEquals(when {
                floating -> "PCM 32 bit 浮点 · 96 kHz · 单声道"
                rate == 0 -> "PCM 16 bit · 44.1 kHz · 单声道"
                else -> "PCM 16 bit · 48 kHz · 单声道"
            },info.output)
            assertEquals(inputHz,info.decodedHz)
            assertEquals(if (rate == 0) inputHz else rate,info.outputHz)
            assertEquals(if (floating) "3072 kbps" else if (rate == 0) "705 kbps" else "768 kbps",info.pcmBitrate)
            if (rate != 0) assertEquals(if (bits == 24) "有 · 96 kHz → 48 kHz" else "有 · 44.1 kHz → 48 kHz",info.conversion)
            assertEquals("AudioTrack",info.engine)
            assertEquals(engine != Engine.TRACK,info.fallback.isNotEmpty())
            player.pause()
            player.seekTo(1200)
            player.applyEngine(Engine.OPENSL,true)
            assertEquals(1200L,player.currentPosition)
            assertFalse(player.playWhenReady)
            assertEquals("123",player.currentMediaItem?.mediaId)
            app.output.attach(null)
            assertEquals(OutputInfo(), app.output.snapshot())
            val request = server.takeRequest()
            assertEquals("/music/emby/Audio/123/universal", request.requestUrl!!.encodedPath)
            assertEquals("sample", request.getHeader("X-Emby-Token"))
        } finally {
            player.release()
            server.shutdown()
        }
    }
}
