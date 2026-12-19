package app.echobay.music

import org.junit.Assert.*
import org.junit.Test

class PlaylistImportTest {
    private val source = Emby(Account("https://library.example","A","1","test","test"))
    private val track = Entry("1","星海","云","月",null,180000,false,"FLAC","Audio",1)

    @Test fun exportedFilesKeepUnicodeQuotedCommasAndTiming() {
        val file = "\uFEFFTrack URI,Track Name,Album Name,Artist Name(s),Duration (ms),ISRC\r\n" +
            "spotify:track:id,\"Up, \"\"Away\"\"\",Ocean,A;B,180000,GB-123"
        assertEquals(ImportRow("Up, \"Away\"","A;B","Ocean",180000,"GB123"),parsePlaylist(file).single())
        val apple = "名称\t表演者\t专辑\t时间\r星海\t云\t月\t180"
        assertEquals(ImportRow("星海","云","月",180000),
            parsePlaylist(readPlaylist(apple.byteInputStream(Charsets.UTF_16))).single())
        assertEquals("云",parsePlaylist("云 - 星海",true).single().artist)
        val m3u = "#EXTM3U\n#EXTINF:180,云 - 星海\nhttps://unused.example/file.mp3\nsong.mp3"
        val rows = parsePlaylist(m3u)
        assertEquals(ImportRow("星海","云"),rows.first())
        assertNotNull(rows.last().error)
    }

    @Test fun conservativeMatchingExplainsSkippedRowsAndKeepsOrder() {
        val songs = listOf(track,track.copy(id="2",title="日出"),track.copy(id="3",title="日出",album="现场"))
        val rows = parsePlaylist("星海 - 云\n星海 - 云\n星海 - 海\n星海 (Live) - 云\n日出 - 云\n坏行") +
            listOf(ImportRow("日出","云","月"), ImportRow("星海","云","月",230000))
        val results = matchPlaylist(rows,source,songs,emptyMap(),emptySet())
        assertEquals(listOf("1","2"),results.flatMap { it.songs }.map { it.id.substringAfter(':') })
        assertEquals(listOf(null,"重复曲目","同名歌曲的歌手不符","曲库中没有这首歌","存在多个版本，需手动选择",
            "缺少歌名或歌手",null,"时长或录音编号不符"),results.map { it.issue })
        assertTrue(results.first().songs.first().id.startsWith(source.tag))
    }

    @Test fun aggregateKeepsAlternativesWithoutDuplicatingExistingSongs() {
        val second = Emby(source.account.copy(user="2"))
        val mix = combine(listOf(source,second))
        val scoped = listOf(source.scoped(track),second.scoped(track))
        val rows = parsePlaylist("星海 - 云")
        fun match(existing: Set<String>) = matchPlaylist(rows,mix,scoped.take(1),mapOf(scoped.first().id to scoped),existing).single()
        assertEquals(scoped,match(emptySet()).songs)
        assertEquals("已在歌单中",match(setOf(scoped.last().id)).issue)
    }
}
