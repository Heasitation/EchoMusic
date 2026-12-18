package app.echobay.music

import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UserListsTest {
    private val alpha = Account("https://alpha.example","Moon","7","one","device")
    private val beta = alpha.copy(base = "https://beta.example",token = "two")
    private val song = Entry("42","晚风来信","潮汐乐队","海边",null,210000,false,"MP3","Audio",4,
        signal = TrackSignal("MP3",128000))
    private val a = Emby(alpha)
    private val b = Emby(beta)

    @Test fun labelsFollowTheServiceNotTheUsername() {
        val original = Profiles(listOf(alpha,beta))
        val edited = original.rename(alpha,"  家庭音乐  ")
        assertEquals("alpha.example",original.title(alpha))
        assertEquals("家庭音乐",edited.label(alpha))
        assertEquals("beta.example",edited.label(beta))
        assertEquals(edited,Profiles.decode(edited.encode(),"device"))
        assertEquals("家庭音乐",edited.activate(alpha.copy(token="new")).label(alpha))
        assertEquals(original,edited.rename(alpha," "))
        assertEquals("",edited.without(alpha).alias(alpha))
        val duplicate = edited.rename(beta,"家庭音乐")
        assertNotEquals(duplicate.label(alpha),duplicate.label(beta))
        val mix = combine(listOf(a,b))
        mix.applyLabels(edited)
        assertEquals("家庭音乐",mix.label(a.scoped(song).id))
        assertEquals("beta.example",mix.label(b.scoped(song).id))
        assertEquals(alpha,mix.origin(a.scoped(song).id).account)
    }

    @Test fun crossProviderQualityRankingAndConflictingVersions() {
        val first = a.scoped(song)
        val second = b.scoped(song.copy(signal=TrackSignal("MP3",320000)))
        val third = Emby(alpha.copy(user="9")).scoped(song.copy(format="M4A",signal=TrackSignal("ALAC",900000,24,96000)))
        val rows = recordings(listOf(first,second,third,first))
        assertEquals(third,rows.songs.single())
        assertEquals(listOf(third,second,first),rows.versions(third))
        for (other in listOf(second.copy(title="晚风来信（Live）"),second.copy(artist="其他艺人"),
            second.copy(album="现场版"),second.copy(duration=235000),second.copy(duration=0),
            second.copy(title="晚风来信 (Remix)"),first.copy(id=a.tag+":77"))) {
            assertEquals(2,recordings(listOf(first,other)).songs.size)
        }
        assertEquals(2,recordings(listOf(first.copy(signal=TrackSignal(isrc="A")),
            second.copy(signal=TrackSignal(isrc="B")))).songs.size)
        assertEquals(1,recordings(listOf(first.copy(signal=TrackSignal(recording="mb")),
            second.copy(album="精选",signal=TrackSignal(recording="mb")))).songs.size)
    }

    @Test fun sourceMetadataRoundTrip() {
        val track = a.parse(JSONObject("""{"Id":"1","Type":"Audio","Name":"曲目","Container":"m4a",
            "ProviderIds":{"MusicBrainzTrack":"record","ISRC":"JP-A-1"},
            "MediaStreams":[{"Type":"Audio","Codec":"alac","BitRate":900000,"SampleRate":96000,"BitDepth":24}]}"""))
        assertTrue(track.audioLabel().contains("无损"))
        assertTrue(track.audioLabel().contains("900 kbps"))
        assertEquals("JPA1",track.signal.isrc)
        assertEquals(track,unpackEntries(packEntries(listOf(track))).single())
        assertEquals(track,a.forPlayback(a.forList(track)))
        assertNull(b.forPlayback(a.forList(track)))
    }

    @Test fun encryptedListSurvivesRestartAndMergesAdditionalSources() = runBlocking {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() },"AES")
        val file = File(kotlin.io.path.createTempDirectory().toFile(),"lists")
        try {
            val lists = UserLists(file) { key }
            val id = lists.name(null,"  夜间驾驶  ")
            val first = a.forList(song)
            val second = b.forList(song.copy(signal = TrackSignal("MP3",320000)))
            lists.add(id,listOf(first,first,second))
            assertFalse(file.readText().contains("夜间驾驶"))
            val restored = UserLists(file) { key }
            restored.load()
            assertEquals("夜间驾驶",restored.lists.single().name)
            assertEquals(second,restored.lists.single().grouped.songs.single())
            assertEquals(2,restored.lists.single().entries.size)
            assertTrue(runCatching { restored.name(null,"夜间驾驶") }.isFailure)
            restored.name(id,"回家")
            restored.remove(id,second)
            assertTrue(restored.lists.single().entries.isEmpty())
            restored.delete(id)
            assertTrue(restored.lists.isEmpty())
        } finally { file.parentFile?.deleteRecursively() }
    }
}
