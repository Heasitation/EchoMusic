package app.echobay.music

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicPlaylistTest {
    @Test fun onlySendThePlaylistNumberToKnownHosts() {
        val netease = PublicPlaylist.parse("歌单分享 https://music.163.com/#/playlist?id=123&userid=9")!!
        assertEquals("https://music.163.com/api/playlist/detail?id=123",netease.endpoint)
        val song = netease.decode(JSONObject("""{"result":{"trackCount":1,"tracks":[
            {"name":"海风","artists":[{"name":"晴"}],"duration":190000}]}}""")).single()
        assertEquals(ImportRow("海风","晴",duration=190000),song)
        assertNull(PublicPlaylist.parse("https://music.163.com.example/playlist?id=123"))
        assertNull(PublicPlaylist.parse("https://music.163.com/song?id=123"))
        assertNull(PublicPlaylist.parse("https://example.org/playlist?id=123"))
    }

    @Test fun qqReportsTruncatedPlaylists() {
        val playlist = PublicPlaylist.parse("https://y.qq.com/n/ryqq/playlist/987")!!
        assertFalse(playlist.netease)
        assertTrue(playlist.endpoint.endsWith("disstid=987"))
        val json = JSONObject("""{"cdlist":[{"songnum":1,"songlist":[
            {"songname":"海风","singer":[{"name":"晴"}],"interval":190}]}]}""")
        assertEquals(ImportRow("海风","晴",duration=190000),playlist.decode(json).single())
        json.getJSONArray("cdlist").getJSONObject(0).put("songnum",21)
        assertTrue(runCatching { playlist.decode(json) }.isFailure)
    }
}
