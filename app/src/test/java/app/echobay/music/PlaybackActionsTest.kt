package app.echobay.music

import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackActionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private val song = Entry("1","秋日","歌手","专辑",null,160000,false,"FLAC","Audio",1)

    @Test fun validatesRoutineTagsAndRejectsUntrustedCalls() {
        val input = Bundle()
        assertNull(routineAction(input))
        input.putString("type","action")
        input.putString("tag","other_play")
        assertNull(routineAction(input))
        for (action in PlaybackAction.entries) {
            input.putString("tag","echomusic_" + action.id)
            assertEquals(action,routineAction(input))
        }
        val provider = SamsungRoutineProvider()
        provider.attachInfo(app,null)
        assertNull(provider.call("performAction",null,input))
        input.putString("type","condition")
        assertNull(routineAction(input))
    }

    @Test fun transportIsIdempotentAndRespectsQueueBoundaries() {
        val p = ExoPlayer.Builder(app).build()
        try {
            assertFalse(p.transport(PlaybackAction.PLAY))
            assertTrue(p.transport(PlaybackAction.PAUSE))
            val api = localSource(app)
            p.setMediaItems(listOf(api.media(song,0),api.media(song.copy(id = "2"),0)))
            assertFalse(p.transport(PlaybackAction.PREVIOUS))
            assertTrue(p.transport(PlaybackAction.NEXT))
            assertEquals(1,p.currentMediaItemIndex)
            assertFalse(p.transport(PlaybackAction.NEXT))
            assertTrue(p.transport(PlaybackAction.LOOP))
            assertTrue(p.transport(PlaybackAction.NEXT))
            assertEquals(0,p.currentMediaItemIndex)
            assertTrue(p.transport(PlaybackAction.SHUFFLE))
            assertTrue(p.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_OFF,p.repeatMode)
            assertTrue(p.transport(PlaybackAction.ORDER))
            assertFalse(p.shuffleModeEnabled)
            p.playWhenReady = true
            repeat(2) { assertTrue(p.transport(PlaybackAction.PAUSE)) }
            assertFalse(p.playWhenReady)
        } finally { p.release() }
    }

    @Test fun encryptedResumeWindowHasNoStreamCredentialsAndIsScoped() {
        val p = ExoPlayer.Builder(app).build()
        val folder = Files.createTempDirectory("resume").toFile()
        try {
            val api = Emby(Account("https://music.example.org","test","one","secret-test-value","device"))
            p.setMediaItems((0..110).map { api.media(song.copy(id = it.toString()),0) },40,12000)
            p.useMode(QueueMode.LOOP)
            val snap = p.resumeWindow()!!
            assertEquals(50,snap.items.size)
            assertEquals("40",snap.items[snap.cursor].id)
            assertEquals(12000L,snap.positionMs)
            assertFalse(snap.toString().contains(api.account.token))
            val store = LibraryCache(folder) { SecretKeySpec(ByteArray(32) { 1 },"AES") }
            runBlocking {
                store.write("one",resumeQuery,snap)
                assertEquals(snap,store.read("one",resumeQuery))
                assertNull(store.read("other",resumeQuery))
            }
        } finally { p.release();folder.deleteRecursively() }
    }

    @Test fun samsungProviderAndRegisteredActionsMatch() {
        val pm = app.packageManager
        val found = pm.resolveContentProvider(app.packageName + ".provider.routines.v3",0)!!
        assertEquals("com.samsung.android.sdk.routines.v3.internal.RoutineSdkContentProvider",found.name)
        assertEquals("com.samsung.android.permission.sdk.routines.v3.ACCESS_ROUTINES",found.readPermission)
        assertEquals(found.readPermission,found.writePermission)
        val tags = mutableSetOf<String>()
        app.resources.getXml(R.xml.routines_actions).use { parser ->
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG || parser.name != "action") continue
                val tag = parser.getAttributeValue(null,"tag")
                assertTrue(tags.add(tag))
                val args = Bundle().apply { putString("type","action"); putString("tag",tag) }
                assertNotNull(routineAction(args))
            }
        }
        assertEquals(PlaybackAction.entries.map { "echomusic_" + it.id }.toSet(),tags)
    }
}
