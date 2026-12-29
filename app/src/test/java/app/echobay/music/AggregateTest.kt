package app.echobay.music

import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class AggregateTest {
    private val accounts = (1..4).map { Account("https://music.invalid","user$it","$it","test","device") }

    @Test fun selectingMembersDoesNotRemoveAccountsOrRouteRequestsThroughHiddenOnes() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        for ((count,enabled) in listOf(3 to 2,4 to 3,4 to 2)) {
            val all = Profiles(accounts.take(count))
            val kept = all.saved.drop(1).take(enabled)
            val next = Profiles.decode(all.withAggregate(kept.map { it.keyId }.toSet()).encode(),"device")
            assertEquals(all.saved,next.saved)
            assertEquals(kept,next.aggregate)
            assertEquals(accounts.first(),app.source(next,SourceMode.SERVER)?.account)
            val mix = requireNotNull(app.source(next,SourceMode.ALL))
            assertEquals(kept,mix.leaves.filter { it.local == null }.map { it.account })
            assertNotEquals(app.source(all,SourceMode.ALL)?.account?.keyId,mix.account.keyId)
            for (hidden in all.saved - kept.toSet()) assertNull(mix.routes[Emby(hidden).tag])
            assertEquals(next,next.withAggregate(emptySet()))
        }
    }

    @Test fun selectingAnExcludedServiceOnItsOwnStillPlaysItsTrackInAMixedPlaylist() {
        val all = Profiles(accounts)
        val filtered = all.withAggregate(setOf(accounts[1].keyId,accounts[2].keyId))
        val solo = Emby(accounts[0])
        val entry = Entry("1","歌名","歌手","",null,42000,false,"FLAC","Audio",0)
        val first = solo.scoped(entry)
        val other = Emby(accounts[1]).scoped(entry)
        val rows = listOf(first,other)
        assertFalse(solo.canPlayListAlone(all,first,rows))
        assertTrue(solo.canPlayListAlone(filtered,first,rows))
        assertFalse(solo.canPlayListAlone(filtered,other,rows))
        assertEquals(entry,solo.forPlayback(first))
        assertNull(solo.forPlayback(other))
    }

    @Test fun oldProfilesDefaultToAllAndMembershipSurvivesRenameAndLogin() {
        val json = JSONObject(Profiles(accounts).encode())
        val rows = json.getJSONArray("profiles")
        for (i in accounts.indices) rows.getJSONObject(i).remove("aggregate")
        val old = Profiles.decode(json.toString(),"device")
        assertEquals(accounts,old.aggregate)
        val hidden = accounts.first()
        val refreshed = hidden.copy(token = "renewed")
        val edited = old.withAggregate(setOf(accounts[1].keyId)).activate(refreshed).rename(refreshed,"家庭")
        val restored = Profiles.decode(edited.encode(),"device")
        assertEquals(listOf(accounts[1]),restored.aggregate)
        assertEquals("家庭",restored.label(refreshed))
        assertEquals(refreshed,restored.current)
        assertTrue(restored.without(accounts[1]).aggregate.isEmpty())
        assertEquals(listOf(hidden,accounts[1]),restored.without(refreshed).activate(hidden).aggregate)
    }
}
