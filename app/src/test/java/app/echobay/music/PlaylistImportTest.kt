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

    @Test fun chineseHeadersAndLegacyEncoding() {
        val file = "sep=;\r\n我喜欢的音乐\r\n序号;歌曲标题;歌手名称;所属专辑;时长(mm:ss)\r\n1;星海;云;月;03:00"
        assertEquals(ImportRow("星海","云","月",180000),
            parsePlaylist(readPlaylist(file.byteInputStream(charset("GB18030")))).single())
        assertEquals(ImportRow("星海","云"),parsePlaylist("艺人名称|歌曲名称\n云|星海").single())
        assertEquals(ImportRow("星海","云"),parsePlaylist("[playlist]\nFile1=ignored\nTitle1=云 - 星海").single())
        assertEquals(ImportRow("星海","云"),parsePlaylist("歌名，歌手\n星海，云").single())
    }

    @Test fun jsonPlaylistReadsLocalMetadata() {
        val nested = """{"playlist":{"tracks":[{"name":"星海","ar":[{"name":"云"}],"al":{"name":"月"},"dt":180000}]}}"""
        val expected = ImportRow("星海","云","月",180000)
        assertEquals(expected,parsePlaylist(nested).single())
        val flat = """[{"songname":"星海","singer":["云"],"albumname":"月","interval":180}]"""
        assertEquals(expected,parsePlaylist(flat).single())
        assertThrows(InputError::class.java) { parsePlaylist("""{"empty":true}""") }
    }

    @Test fun xlsxSupportsSparseCellsSharedStringsAndInlineLabels() {
        fun sheet(xml: String): String {
            val bytes = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use {
                it.putNextEntry(java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"))
                it.write(xml.toByteArray())
                it.putNextEntry(java.util.zip.ZipEntry("xl/sharedStrings.xml"))
                it.write("<sst><si><t>歌手名称</t></si><si><t>星海</t></si></sst>".toByteArray())
            }
            return readPlaylist(bytes.toByteArray().inputStream())
        }
        val xml = """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
            <row><c r="A1" t="inlineStr"><is><t>歌曲名</t></is></c><c r="C1" t="s"><v>0</v></c></row>
            <row><c r="A2" t="s"><v>1</v></c><c r="C2" t="inlineStr"><is><t>云</t></is></c></row>
            </sheetData></worksheet>"""
        assertEquals(ImportRow("星海","云"),parsePlaylist(sheet(xml)).single())
        assertThrows(InputError::class.java) { sheet("<!DOCTYPE worksheet>$xml") }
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
