package app.echobay.music

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourcesTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private fun song(name: String) = Entry(name,name,"","",null,0,false,"","Audio",0)
    @Test fun localResultsStayOnTopWhenHigherQualityCloudCopyArrives() {
        val song = song("Blue").copy(artist="Luna",album="Sky",duration=180000,format="MP3")
        val local = song.copy(id="phone:1")
        val better = song.copy(id="server:1",format="FLAC")
        val other = song.copy(id="server:2", title="Autumn")
        val (index,versions) = searchIndex(listOf(other,better,local),"phone")
        assertEquals(listOf(local,other),index.songs)
        assertEquals(listOf("本","A"),index.groups.map { it.letter })
        assertEquals(listOf(better,local),versions[local.id])
        assertEquals(2,index.groups.last().row)
        val combined = searchIndex(listOf(other,better,local),"phone",alphabetic = true).first
        assertEquals(listOf("A","B"),combined.groups.map { it.letter })
        assertEquals(listOf(other,local),combined.songs)
    }

    @Test fun localSearchHasPinyinRailInsteadOfOneLocalBucket() {
        val matches = listOf("枫","青花瓷","Falling","安静","123").mapIndexed { n,name ->
            song(name).copy(id="phone:$n")
        }
        val index = searchIndex(matches,"phone").first
        assertEquals(listOf("A","F","Q","#"),index.groups.map { it.letter })
        assertEquals(2,index.groups[1].count)
        assertEquals(2,index.groups[1].row)
    }
    @Test fun alphabetSupportsPinyinAndLatin() {
        val songs = listOf("枫","Fly","周末","爱的故事","《风》","2026","Galaxy").map(::song)
        val index = letterIndex(songs,false)
        assertEquals(listOf("A","F","G","Z","#"),index.groups.map { it.letter })
        assertEquals(3,index.groups[1].count)
        assertEquals(6,index.groups[2].row)
        assertEquals(5,letterIndex(songs,true).groups[2].row)
    }

    @Test fun profilesWithSameHostAndIdsKeepIndependentAuthAndPagination() = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val u = request.getHeader("X-Emby-Token")
                    if (url.encodedPath.contains("/Audio/") || url.encodedPath.endsWith("/Images/Primary"))
                        return MockResponse().setBody("$u")
                    if (url.encodedPath.endsWith("/FavoriteItems/1")) return MockResponse().setResponseCode(204)
                    val count = if (u == "one") 1 else 6
                    val offset = url.queryParameter("StartIndex")!!.toInt()
                    val limit = url.queryParameter("Limit")!!.toInt()
                    val rows = (1..count).drop(offset).take(limit).joinToString {
                        """{"Type":"Audio","Id":"$it","AlbumId":"8","Name":"$u$it"}"""
                    }
                    return MockResponse().setBody("""{"Items":[$rows],"TotalRecordCount":$count}""")
                }
            }
            server.start()
            val sources = listOf("one","two").map { Emby(Account(server.url("/music").toString(),it,it,it,"phone")) }
            val mix = combine(sources)
            val page = mix.load(Query(Kind.ALL),limit = 4)
            assertEquals(7,page.total)
            val next = mix.load(Query(Kind.ALL),page.items.size,4,page.cursor)
            val songs = page.items + next.items
            assertEquals(7,songs.distinctBy { it.id }.size)
            val second = songs[1]
            assertEquals("two1",second.title)
            assertEquals("8",mix.raw(second.albumId))
            assertEquals("two",mix.origin(second.albumId).account.user)
            val client = Network.routedClient(mix::authFor)
            val uri = mix.media(second,0).localConfiguration!!.uri.toString()
            for (url in listOf(uri,second.artwork!!)) {
                client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals("two",it.body!!.string()) }
            }
            mix.favorite(second.id,true)
            val calls = List(server.requestCount) { server.takeRequest() }
            assertTrue(calls.none { it.requestUrl!!.queryParameter(ROUTE) != null })
            assertEquals("/music/emby/Users/two/FavoriteItems/1",calls.last().path)
            assertEquals("two",calls.last().getHeader("X-Emby-Token"))
        }
    }

    @Test fun unavailableServiceDoesNotHideHealthyService() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"4","Name":"Fly","Type":"Audio"}],"TotalRecordCount":1}"""))
            val mix = combine(listOf("one","two").map { Emby(Account(server.url("/$it").toString(),it,it,it,"phone")) })
            val page = mix.load(Query(Kind.SEARCH,"Fly"))
            assertNotNull(page.notice)
            assertEquals("Fly",page.items.single().title)
        }
    }

    @Test fun localOnlySessionAndAggregateMembership() {
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        val model = MusicModel(app)
        model.selectMode(SourceMode.PHONE)
        assertEquals(SourceMode.PHONE,model.api!!.account.mode)
        assertTrue(model.phoneAllowed)
        assertTrue(app.profiles.saved.isEmpty())
        val accounts = Profiles(listOf(Account("https://example.org","Echo","one","test","test")))
        val aggregate = app.source(accounts,SourceMode.ALL)!!
        assertEquals(2,aggregate.sources.size)
        assertEquals(accounts.current,aggregate.sources.first().account)
        assertNotNull(aggregate.sources.last().local)
        Shadows.shadowOf(app).denyPermissions(audioPermission)
        assertEquals(1,app.source(accounts,SourceMode.ALL)!!.sources.size)
        assertNull(app.source(Profiles(),SourceMode.PHONE))
    }

    private fun provideLocalRows(rows: MatrixCursor.() -> Unit) {
        Shadows.shadowOf(app).grantPermissions(audioPermission)
        ShadowContentResolver.registerProviderInternal("media",object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): MatrixCursor {
                assertTrue(selection!!.contains("is_music"))
                assertTrue(selection.contains("is_ringtone"))
                return MatrixCursor(projection).apply(rows)
            }
            override fun getType(uri: Uri): String? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        })
    }

    @Test fun localHistoryPagesFollowPlayOrderAndSkipMissingFiles() = runBlocking {
        provideLocalRows {
            for (i in 1..20_000) addRow(arrayOf<Any>(i,"Track $i","","",0,60000,0,"$i.flac","audio/flac",1024L))
        }
        val local = PhoneLibrary(app)
        suspend fun page(offset: Int) = local.load(Query(Kind.HISTORY),offset,50)
        assertTrue(page(0).items.isEmpty())
        // A full saved history in playback order. One file has since been removed.
        val ids = (1..500).map { ((it * 997) % 20_000 + 1).toString() }
        val missing = 24
        val saved = ids.toMutableList().apply { set(missing,"30000") }
        app.prefs.edit().putString("phone.history",saved.joinToString(",")).apply()
        val expected = saved.filterNot { it == "30000" }
        local.favorite(expected[50],true)
        val pages = (0 until expected.size step 50).map { page(it) }
        assertTrue(pages.all { it.total == expected.size })
        assertEquals(expected,pages.flatMap { it.items }.map { it.id })
        assertTrue(pages[1].items.first().favorite)
        assertTrue(page(500).items.isEmpty())
        local.played(expected.last())
        assertEquals(expected.last(),page(0).items.first().id)
    }

    @Test fun localScanPlayFavoriteHistoryAndPermission() = runBlocking {
        provideLocalRows {
            addRow(arrayOf<Any>(31,"枫","歌手","秋天",77,33333,3,"song.flac","audio/flac",4000000L))
            addRow(arrayOf<Any>(47,"影片","导演","电影",78,44444,0,"film.mp4","video/mp4",5000000L))
        }
        val local = localSource(app)
        val row = local.load(Query(Kind.ALL)).items.single()
        assertEquals("枫",row.title)
        assertEquals("FLAC",row.format)
        assertEquals(row,local.load(Query(Kind.ALBUM,"77")).items.single())
        assertEquals("歌手",local.load(Query(Kind.ARTISTS)).items.single().title)
        val mix = combine(listOf(local))
        val song = mix.load(Query(Kind.SEARCH,"秋天")).items.single()
        val combined = combine(listOf(Emby(Account("https://example.org","Echo","u","t","d")),local))
        assertEquals(song,combined.load(Query(Kind.LOCAL)).items.single())
        assertEquals(row,local.load(Query(Kind.LOCAL)).items.single())
        val media = mix.media(song,128000)
        assertEquals("content://media/external/audio/media/31",media.localConfiguration!!.uri.toString())
        assertEquals(0,media.mediaMetadata.extras!!.getInt("quality"))
        mix.favorite(song.id,true)
        mix.report(song.id,"p","Start",0,false)
        assertTrue(local.load(Query(Kind.FAVORITES)).items.single().favorite)
        assertEquals("31",local.load(Query(Kind.HISTORY)).items.single().id)
        Shadows.shadowOf(app).denyPermissions(audioPermission)
        assertTrue(runCatching { local.load(Query(Kind.ALL)) }.isFailure)
    }
}
