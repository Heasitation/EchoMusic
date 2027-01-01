package app.echobay.music

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class FeaturesTest {
    private val account = Account("https://alpha.example.org","Luna","1","LocalToken","device")
    private fun song(id: String, artist: String, genre: String = "Rock", count: Int = 0) =
        Entry(id,"Song $id",artist,"Album",null,185000,false,"FLAC","Audio",1,genres=listOf(genre),plays=count)

    @Test fun sourceGradesRequirePreciseEvidence() {
        val cd = TrackSignal("FLAC",depth = 16,rate = 44100,channels = 2)
        assertEquals(AudioGrade.CD,cd.grade)
        val otherEncode = TrackSignal("AAC",rate = 96000,depth = 24,channels = 2)
        assertEquals(AudioGrade.LOSSLESS,TrackSignal("FLAC").fillFrom(otherEncode).grade)
        assertNull(otherEncode.fillFrom(cd).grade)
        assertEquals(AudioGrade.CD,TrackSignal("flac").fillFrom(cd).grade)
        assertEquals(AudioGrade.HIFI,cd.copy(rate = 48000).grade)
        assertEquals(AudioGrade.HIFI,cd.copy(depth = 24).grade)
        assertEquals(AudioGrade.HI_RES,cd.copy(codec = "PCM_S24LE",rate = 88200,depth = 24).grade)
        assertEquals(AudioGrade.LOSSLESS,cd.copy(depth = 0).grade)
        for (codec in listOf("WAV","PCM_ALAW","M4A","MP3","AAC","EAC3","TRUEHD","")) {
            assertNull(cd.copy(codec = codec,bitrate = 3000000,rate = 96000,depth = 24).grade)
        }
        val item = org.json.JSONObject("""{"MediaSources":[{"DefaultAudioStreamIndex":1,"MediaStreams":[
            {"Type":"Audio","Index":0,"Codec":"eac3","Profile":"Dolby Atmos"},
            {"Type":"Audio","Index":1,"Codec":"eac3","Title":"Atmos","Channels":8}]}]}""")
        assertNull(TrackSignal.from(item).grade)
        item.getJSONArray("MediaSources").getJSONObject(0).put("DefaultAudioStreamIndex",0)
        val joc = TrackSignal.from(item)
        assertEquals(AudioGrade.ATMOS,TrackSignal.unpack(joc.pack()).grade)
        assertEquals(AudioGrade.ATMOS,TrackSignal("EAC3_JOC").grade)
        assertNull(TrackSignal("AAC").fillFrom(joc).grade)
        assertEquals("CD 规格 · 无损",SongInfo(local = cd).rows(song("1","Band"),null)["音源规格"])
    }

    @Test fun sourceFileSizeSurvivesPlaybackMetadataAndLists() {
        val json = org.json.JSONObject("""{"MediaSources":[{"Size":3200000000}],"Size":123}""")
        val row = song("a","Test").copy(signal = TrackSignal.from(json))
        val restored = unpackEntries(packEntries(listOf(row))).single()
        assertEquals(3200000000L,restored.signal.bytes)
        assertEquals("3.20 GB",SongInfo().rows(restored,null)["文件大小"])
        assertEquals("12.50 MB",SongInfo(org.json.JSONObject("""{"Size":12500000}""")).rows(row,null)["文件大小"])
        assertEquals("未知",SongInfo().rows(song("b","Test"),null)["文件大小"])
        assertEquals("未知",SongInfo(org.json.JSONObject("""{"Path":"a.STRM","Size":84}""")).sizeLabel(row))
        val versions = org.json.JSONObject("""{"Id":"b","MediaSources":[{"Size":100},{"Id":"b","Size":1234}]}""")
        assertEquals("1.23 KB",SongInfo(versions).sizeLabel(row))
        assertEquals(0L,TrackSignal.unpack(org.json.JSONArray("""["FLAC",123]""")).bytes)
    }

    @Test fun partialDetailsFillFromTheSameSourceAndLibrary() {
        val row = song("b","Test").copy(duration = 100000,signal = TrackSignal(channels = 2,bytes = 20000000))
        val data = org.json.JSONObject("""{"MediaStreams":[{"Type":"Audio","SampleRate":44100}],
            "MediaSources":[{"MediaStreams":[{"Type":"audio","Codec":"flac","BitsPerSample":16}]}]}""")
        assertEquals("FLAC · 16 bit · 44.1 kHz · 立体声 · 约 1600 kbps",SongInfo(data).original(row))
        assertFalse(SongInfo(data).original(row.copy(format = "strm")).contains("kbps"))
        val multi = org.json.JSONObject("""{"MediaSources":[{"DefaultAudioStreamIndex":2,"MediaStreams":[
            {"Type":"Audio","Index":1,"BitRate":320000},{"Type":"Audio","Index":2,"Bitrate":128000}]}]}""")
        assertEquals(128000,TrackSignal.from(multi).bitrate)
        assertEquals(0,averageBits(Long.MAX_VALUE,0))
    }

    @Test fun oldSessionAndServiceIsolation() {
        val old = """{"base":"https://alpha.example.org","name":"Luna","id":"1","token":"LocalToken"}"""
        val profiles = Profiles.decode(old,"device")
        assertEquals(account, profiles.current)
        val other = account.copy(base="https://beta.example.org", token="BetaToken")
        val next = profiles.activate(other)
        assertEquals(2, next.saved.size)
        assertEquals(other, Profiles.decode(next.encode(),"device").current)
        val replaced = next.activate(account.copy(token="Fresh"))
        assertEquals(2, replaced.saved.size)
        assertEquals("Fresh",replaced.current?.token)
        assertEquals(other, replaced.without(replaced.current!!).current)
        assertEquals(profiles,next.without(other))
    }

    @Test fun familiarArtistsAndVariety() {
        val history = listOf(song("h","Nova","Folk",12))
        val inventory = listOf(song("1","Nova","Folk"), song("2","Other","Folk"),song("3","Nova","Jazz"),
            song("4","New"),song("5","Different"),song("6","Luna","Jazz"))
        val recommendation = Ranker.rank(inventory, history, emptyList(),emptyList(),inventory,"one")
        assertEquals("1",recommendation.picks.first().id)
        assertTrue(recommendation.picks.none { it.id == "h" })
        assertEquals(recommendation.picks.size,recommendation.picks.map { it.artist }.distinct().size)
        val cold = Ranker.rank(inventory,emptyList(),emptyList(),emptyList(),emptyList(),"day1")
        assertEquals(cold, Ranker.rank(inventory,emptyList(),emptyList(),emptyList(),emptyList(),"day1"))
        assertNotEquals(cold.daily, Ranker.rank(inventory,emptyList(),emptyList(),emptyList(),emptyList(),"day2").daily)
        assertTrue(cold.live.isEmpty())
    }

    @Test fun smartMixDoesNotPrefetchChartResources() = runBlocking {
        val web = MockWebServer()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val id = when {
                    url.encodedPath.endsWith("/Sessions") -> return MockResponse().setResponseCode(403)
                    url.encodedPath.endsWith("/InstantMix") -> "mix"
                    url.queryParameter("Filters") == "IsPlayed" -> "recent"
                    url.queryParameter("IncludeItemTypes") == "Playlist" -> return MockResponse().setBody(
                        """{"Items":[{"Id":"chart","Type":"Playlist","Name":"本周热歌榜"}]}""")
                    url.encodedPath.endsWith("/Playlists/chart/Items") -> "hot"
                    else -> "other"
                }
                return MockResponse().setBody("""{"Items":[{"Id":"$id","Name":"$id","Type":"Audio"}]}""")
            }
        }
        web.start()
        try {
            val d = Emby(account.copy(base = web.url("/proxy").toString())).discover(listOf(song("new","N")))
            assertTrue(d.live.isEmpty())
            val calls = List(web.requestCount) { web.takeRequest() }
            assertFalse(calls.any { it.path!!.contains("/Sessions") || it.path!!.contains("/Playlists/") || it.path!!.contains("SearchTerm") })
            assertTrue(d.picks.any { it.id == "mix" })
        } finally { web.shutdown() }
    }

    @Test fun liveOnlyIncludesOtherActivePermittedMusic() = runBlocking {
        val web = MockWebServer()
        web.enqueue(MockResponse().setBody("""[
            {"UserId":"1","NowPlayingItem":{"Type":"Audio","Id":"self"}},
            {"UserId":"2","NowPlayingItem":{"Type":"Movie","Id":"film"}},
            {"UserId":"3","PlayState":{"IsPaused":true},"NowPlayingItem":{"Type":"Audio","Id":"pause"}},
            {"UserId":"4","NowPlayingItem":{"Type":"Audio","Id":"ok"}},
            {"UserId":"5","NowPlayingItem":{"Type":"Audio","Id":"hidden"}}]"""))
        web.enqueue(MockResponse().setBody("""{"Items":[{"Id":"ok","Name":"Song"},{"Id":"notlive","Name":"other"}]}"""))
        web.start()
        try {
            val songs = Emby(account.copy(base=web.url("/proxy").toString())).activeSongs()
            assertEquals(listOf("ok"),songs.map { it.id })
            assertEquals("/proxy/emby/Sessions",web.takeRequest().path)
            assertEquals("ok,hidden",web.takeRequest().requestUrl!!.queryParameter("Ids"))
        } finally { web.shutdown() }
    }

    @Test fun enhancedLyricsTimingAndSeek() {
        val lrc = LyricParser.text("[offset:+200]\n[00:01.2]<00:01.20>海<00:02.20>风<00:03.20>\n[00:04.2][00:07.20]再来","音乐服")!!
        assertEquals(-1,lrc.active(999))
        assertEquals(0,lrc.active(1000))
        assertEquals("海风",lrc.rows.first().text)
        assertEquals(.5f,lrc.rows.first().fill(1500,4000),.001f)
        assertEquals(1.75f,lrc.rows.first().fill(2750,4000),.001f)
        assertEquals(2,lrc.active(7100))
        assertEquals(1,lrc.active(4200))
        assertEquals("逐字时间轴", lrc.mode)
    }

    @Test fun longWordTimingsKeepLastMatchingCueAcrossSeeksAndMalformedTimestamps() {
        val cues = List(96) { LyricCue(100L + it / 2 * 100L,it) }
        val line = LyricLine(0,"字".repeat(cues.size),cues)
        assertEquals(1f,line.fill(100,6000),0f)
        assertEquals(1.5f,line.fill(150,6000),0f)
        val unordered = cues.toMutableList().apply { this[90] = LyricCue(120,90) }
        for (data in listOf(cues,unordered)) {
            val actual = line.copy(cues = data)
            // A sequential list always takes the original reverse scan.
            val reference = line.copy(cues = java.util.LinkedList(data))
            for (at in 6100L downTo -1L)
                assertEquals(reference.fill(at,6000),actual.fill(at,6000),0f)
        }
    }

    @Test fun subtitleAndPlainFormats() {
        val plain = LyricParser.text("春天\n夏天","文件")!!
        assertFalse(plain.timed)
        assertEquals(-1,plain.active(999))
        val srt = LyricParser.text("1\n00:00:02,350 --> 00:00:05,000\n远方\n\n2\n00:00:06,010 --> 00:00:10,000\n大海","srt")!!
        assertEquals(listOf(2350L,6010L),srt.rows.map { it.start })
        val raw = byteArrayOf(3,101,110,103,0) + "山海".toByteArray()
        assertEquals("山海",unsyncedId3(raw))
        assertNull(LyricParser.text("<html>login</html>","no"))
    }

    @Test fun serverLrcAndTicksAndOnlinePrivacy() = runBlocking {
        val web = MockWebServer()
        web.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"m1","MediaStreams":[{"Type":"Subtitle","Index":3,"Codec":"lrc"}]}]}"""))
        web.enqueue(MockResponse().setBody("[00:02.34]你好"))
        web.enqueue(MockResponse().setBody("{}"))
        web.enqueue(MockResponse().setBody("""{"Lyrics":[{"Start":45000000,"Text":"时间"}]}"""))
        web.enqueue(MockResponse().setBody("""{"syncedLyrics":"[00:00.2]Here","duration":185}"""))
        web.start()
        try {
            val api = Emby(account.copy(base=web.url("/home").toString()))
            val repo = LyricLibrary(onlineBase=web.url("/api/get"))
            assertEquals(2340L,repo.server(api,"item")!!.rows.first().start)
            assertEquals(4500L,repo.server(api,"two")!!.rows.first().start)
            assertEquals("Here",repo.online(song("1","River"))!!.rows.first().text)
            assertEquals("LocalToken",web.takeRequest().getHeader("X-Emby-Token"))
            assertEquals("/home/emby/Items/item/m1/Subtitles/3/Stream.lrc",web.takeRequest().path)
            web.takeRequest()
            assertEquals("/home/emby/Audio/two/Lyrics",web.takeRequest().path)
            val q=web.takeRequest()
            assertNull(q.getHeader("X-Emby-Token"))
            assertNull(q.getHeader("Authorization"))
            assertEquals(setOf("track_name","artist_name","album_name","duration"),q.requestUrl!!.queryParameterNames)
            assertFalse(q.path!!.contains("LocalToken"))
        } finally { web.shutdown() }
    }
}
