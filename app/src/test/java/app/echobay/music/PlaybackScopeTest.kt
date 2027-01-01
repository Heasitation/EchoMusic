@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30,35])
class PlaybackScopeTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private val web = MockWebServer()
    private lateinit var all: Profiles
    private lateinit var model: MusicModel
    private lateinit var player: ForwardingPlayer
    private var prepares = 0
    private var stops = 0
    private var state = Player.STATE_READY
    private val song = Entry("1","同名","艺术家","",null,120000,false,"FLAC","Audio",1)

    // Robolectric has no AndroidKeyStore. Prime the durable side only, so the
    // actual selection, queue handoff and resource invalidation still run.
    private fun persisted(profiles: Profiles) = ReflectionHelpers.setField(app,"profiles",profiles)

    @Before fun setup() {
        all = Profiles((1..4).map { Account(web.url("/").toString().trimEnd('/'),"User $it","$it","test-$it","device") })
        persisted(all)
        app.store(all,app.source(all,SourceMode.SERVER))
        model = MusicModel(app)
        player = object : ForwardingPlayer(ExoPlayer.Builder(app).build()) {
            override fun prepare() { prepares++ }
            override fun stop() { stops++; super.stop() }
            override fun getPlaybackState() = state
        }
        model.player = player
    }

    @After fun release() {
        player.release()
        web.shutdown()
    }

    private fun play(first: Entry) {
        model.play(listOf(first,first.copy(id=first.id + "2")),0)
        model.queue = QueueRows(player.currentTimeline)
        model.current = player.currentMediaItem!!.entry()
        player.seekTo(12345L)
    }

    private fun aggregate(members: List<Account>) {
        val ids = members.map { it.keyId }.toSet()
        persisted(model.profiles.withAggregate(ids))
        assertTrue(model.saveAggregate(ids))
        assertEquals(members,model.api!!.leaves.map { it.account })
    }

    @Test fun browsingAnExpandedOrNarrowerMixLeavesTheLiveTimelineAlone() {
        play(song)
        val before = player.currentTimeline
        val queue = model.queue
        model.selectMode(SourceMode.ALL)
        assertEquals(SourceMode.ALL,model.api!!.account.mode)
        assertSame(before,player.currentTimeline)
        assertTrue(player.playWhenReady)
        aggregate(all.saved.take(3))
        player.pause()
        aggregate(all.saved)
        assertFalse(player.playWhenReady)
        player.play()
        state = Player.STATE_BUFFERING
        aggregate(all.saved.drop(1))
        assertTrue(player.playWhenReady)
        assertSame(queue,model.queue)
        assertSame(before,player.currentTimeline)
        assertEquals(12345L,player.currentPosition)
        assertEquals(0,stops)
        assertEquals(1,prepares)
        model.skipTrack(true)
        assertEquals("12",player.currentMediaItem?.mediaId)
    }

    @Test fun sameHostAndItemIdKeepTheirOwnCredentialUntilExplicitPlayback() {
        val first = all.saved.first()
        val other = all.saved[1]
        play(song)
        val original = player.currentMediaItem!!.localConfiguration!!.uri
        persisted(all.activate(other))
        model.select(other)
        fun checkOwner(url: String, owner: Account) {
            web.enqueue(MockResponse().setBody("ok"))
            app.client.newCall(Request.Builder().url(url).build()).execute().close()
            assertTrue(web.takeRequest().getHeader("X-Emby-Token") == owner.token)
        }
        checkOwner(original.toString(),first)
        model.play(listOf(song),0)
        checkOwner(player.currentMediaItem!!.localConfiguration!!.uri.toString(),other)
    }

    @Test fun revokingHiddenQueueOwnerStillStopsPlayback() {
        play(song)
        model.selectMode(SourceMode.ALL)
        aggregate(all.saved.drop(1))
        assertEquals(0,stops)
        val hidden = all.saved.first()
        persisted(model.profiles.without(hidden))
        model.remove(hidden,expired = true)
        assertEquals(1,stops)
        assertEquals(0,player.mediaItemCount)
        assertNull(model.current)
        assertTrue(model.queue.isEmpty())
        assertEquals(all.saved.drop(1),model.api!!.leaves.map { it.account })
    }

    @Test fun activeMixKeepsHiddenRowsAndRestoresTheSameOrderedSources() {
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        val first = mix.sources.first()
        val last = mix.sources.last()
        model.play(listOf(first.scoped(song),last.scoped(song)),0)
        model.queue = QueueRows(player.currentTimeline)
        model.current = player.currentMediaItem!!.entry()
        player.seekTo(23000L)
        player.pause()
        val prior = player.currentTimeline
        aggregate(all.saved.drop(1))
        assertSame(mix,model.playbackApi)
        assertNull(model.browsingCurrentId)
        assertSame(prior,player.currentTimeline)
        assertEquals(23000L,player.currentPosition)
        assertFalse(player.playWhenReady)
        val restored = app.savedQueueSource()!!
        assertEquals(mix.account.keyId,restored.account.keyId)
        assertEquals(first.account,restored.origin(model.queue.first().id).account)
        assertEquals(last.account,restored.origin(model.queue.last().id).account)
        val route = app.prefs.getString("queue.source",null)!!
        assertTrue(all.saved.none { route.contains(it.token) || route.contains(it.base) })
        model.skipTrack(true)
        model.current = player.currentMediaItem!!.entry()
        assertEquals(last.scoped(song).id,model.browsingCurrentId)
        assertFalse(player.playWhenReady)
        assertEquals(0,stops)
    }

    @Test fun nextMapsTheOriginalServiceAndRejectsUnrelatedDuplicateIds() {
        play(song)
        val owner = model.playbackApi!!
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        assertEquals(owner.scoped(song).id,model.browsingCurrentId)
        val before = player.currentMediaItem
        model.playNext(mix.sources[1].scoped(song))
        assertEquals(2,player.mediaItemCount)
        model.playNext(owner.scoped(song.copy(id="3")))
        assertEquals(3,player.mediaItemCount)
        assertEquals("3",player.getMediaItemAt(1).mediaId)
        assertEquals("1",player.getMediaItemAt(1).localConfiguration!!.uri.getQueryParameter("UserId"))
        assertEquals(before,player.currentMediaItem)
        assertEquals(12345L,player.currentPosition)
        assertEquals(1,prepares)
    }

    @Test fun unrelatedRemovalKeepsPlaybackButRevokedPhonePermissionDoesNot() {
        play(song)
        val other = all.saved.last()
        persisted(model.profiles.without(other))
        model.remove(other,expired = true)
        assertEquals(0,stops)
        assertEquals(12345L,player.currentPosition)
        org.robolectric.Shadows.shadowOf(app).grantPermissions(audioPermission)
        model.selectMode(SourceMode.PHONE)
        play(song)
        assertNotNull(model.playbackApi?.local)
        model.selectMode(SourceMode.SERVER)
        assertEquals(0,stops)
        org.robolectric.Shadows.shadowOf(app).denyPermissions(audioPermission)
        model.selectMode(SourceMode.SERVER)
        assertEquals(1,stops)
        assertNull(app.queueOwner)
        assertNull(app.savedQueueSource())
    }

    @Test fun delayedSelectionFollowsBrowsingButYieldsToPauseAndSkip() {
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun request(during: () -> Unit) {
            val ready = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val rows = object : AbstractList<Entry>() {
                override val size = 128
                override fun get(index: Int): Entry {
                    if (index == 1) {
                        ready.countDown()
                        check(release.await(15,java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return song.copy(id = "n$index")
                }
            }
            model.play(rows,0)
            val task = model.queueBuild!!
            try {
                assertTrue(ready.await(10,java.util.concurrent.TimeUnit.SECONDS))
                during()
            } finally { release.countDown() }
            val until = System.nanoTime() + 15_000_000_000L
            while (!task.isCompleted && System.nanoTime() < until) {
                main.idle()
                Thread.yield()
            }
            assertTrue(task.isCompleted)
        }
        play(song)
        val owner = model.playbackApi
        request { model.selectMode(SourceMode.ALL); player.pause() }
        assertFalse(player.playWhenReady)
        assertEquals("1",player.currentMediaItem!!.mediaId)
        model.selectMode(SourceMode.SERVER)
        request { model.selectMode(SourceMode.ALL); model.skipTrack(true) }
        assertEquals("12",player.currentMediaItem!!.mediaId)
        assertSame(owner,model.playbackApi)
        model.selectMode(SourceMode.SERVER)
        val chosen = model.api
        request { model.selectMode(SourceMode.ALL) }
        assertSame(chosen,model.playbackApi)
        assertEquals("n0",player.currentMediaItem!!.mediaId)
        assertEquals(128,player.mediaItemCount)
        assertTrue(player.playWhenReady)
        assertEquals(0,stops)
    }
    @Test fun deletingUnusedMemberOfPlayingMixKeepsTimelineAndForgetsItsRoute() {
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        val (a,b,_,d) = mix.sources
        val rows = listOf(a.scoped(song),d.scoped(song),a.scoped(song))
        model.play(rows,0)
        model.queue = QueueRows(player.currentTimeline)
        model.current = player.currentMediaItem!!.entry()
        player.seekTo(12500L)
        val timeline = player.currentTimeline
        val queue = model.queue
        val active = player.currentMediaItem
        val oldUrl = b.mark(b.stream("1","expired",0))
        mix.hlsOwners["playing"] = a.account
        mix.hlsOwners["expired"] = b.account
        val saved = model.profiles.without(b.account)
        persisted(saved)
        model.remove(b.account,expired = true)
        assertEquals(0,stops)
        assertEquals(1,prepares)
        assertSame(timeline,player.currentTimeline)
        assertSame(queue,model.queue)
        assertEquals(active,player.currentMediaItem)
        assertEquals(12500L,player.currentPosition)
        assertTrue(player.playWhenReady)
        val kept = model.playbackApi!!
        assertNull(kept.authFor(okhttp3.Request.Builder().url(oldUrl).build().url))
        assertNull(kept.hlsOwners["expired"])
        assertEquals(a.account,kept.hlsOwners["playing"])
        assertEquals(saved.saved,app.savedQueueSource()!!.leaves.map { it.account })
        model.skipTrack(true)
        assertEquals(rows[1].id,player.currentMediaItem?.mediaId)
        model.skipTrack(true)
        assertEquals(rows.last().id,player.currentMediaItem?.mediaId)
    }

    @Test fun removingOnlyInactiveTracksKeepsPausedOccurrenceAndDropsRevokedRows() {
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        val (a,b,c) = mix.sources
        val rows = listOf(b,a,b,b,a,c,b).map { it.scoped(song) }
        model.play(rows,4)
        model.queue = QueueRows(player.currentTimeline)
        model.current = player.currentMediaItem!!.entry()
        player.seekTo(15000L)
        player.pause()
        val active = player.currentMediaItem
        persisted(model.profiles.without(b.account))
        model.remove(b.account,expired = true)
        assertEquals(0,stops)
        assertEquals(1,prepares)
        assertEquals(active,player.currentMediaItem)
        assertEquals(15000L,player.currentPosition)
        assertFalse(player.playWhenReady)
        assertEquals(1,player.currentMediaItemIndex)
        assertEquals(listOf(rows[1].id,rows[4].id,rows[5].id),
            (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
        persisted(model.profiles.without(a.account))
        model.remove(a.account,expired = true)
        assertEquals(1,stops)
        assertEquals(0,player.mediaItemCount)
        assertNull(app.queueOwner)
    }

    @Test fun interleavedRemovalBoundsPlaylistUpdatesAndPreservesShuffleAndSession() {
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        val (a,b,c) = mix.sources
        val transport = ExoPlayer.Builder(app).build()
        try {
            model.player = transport
            app.bindQueue(mix)
            val entries = List(400) { mix.media(listOf(a,b,c,b)[it % 4].scoped(song),0) }
            transport.setMediaItems(entries,202,16000L)
            transport.shuffleModeEnabled = true
            val order = entries.indices.shuffled(kotlin.random.Random(14))
            transport.setShuffleOrder(androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(order.toIntArray(),12))
            val expected = order.map { entries[it] }.filterNot { it.mediaId.startsWith(b.tag + ":") }
            var changes = 0
            transport.addListener(object : Player.Listener {
                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline,reason: Int) {
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) changes++
                }
            })
            persisted(model.profiles.without(b.account))
            model.remove(b.account,expired = true)
            assertEquals(200,transport.mediaItemCount)
            assertEquals(entries[202],transport.currentMediaItem)
            assertEquals(101,transport.currentMediaItemIndex)
            assertEquals(16000L,transport.currentPosition)
            assertFalse(transport.playWhenReady)
            assertTrue(transport.shuffleModeEnabled)
            assertEquals(expected,transport.currentTimeline.shuffleSequence().map(transport::getMediaItemAt))
            assertTrue("Playlist changes: $changes",changes in 1..3)
        } finally { transport.release() }
    }

    @Test fun removingServiceDuringFirstWindowRetainsTheRestOfTheAuthorizedQueue() {
        model.selectMode(SourceMode.ALL)
        val mix = model.api!!
        val (a,b,c) = mix.sources
        val rows = List(600) { i ->
            val source = when {
                i == 37 || i == 599 -> b
                i % 2 == 0 -> a
                else -> c
            }
            source.scoped(song.copy(id = (i / 2).toString()))
        }
        var first = 0
        model.player = object : ForwardingPlayer(player) {
            override fun play() {
                super.play()
                first = mediaItemCount
                pause()
                persisted(model.profiles.without(b.account))
                model.remove(b.account,expired = true)
            }
        }
        model.play(rows,302)
        val task = model.queueBuild!!
        val until = System.nanoTime() + 15_000_000_000L
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        while (!task.isCompleted && System.nanoTime() < until) {
            main.idle()
            Thread.yield()
        }
        assertTrue(task.isCompleted)
        assertEquals(32,first)
        assertEquals(0,stops)
        assertEquals(1,prepares)
        assertFalse(player.playWhenReady)
        assertEquals(rows[302].id,player.currentMediaItem?.mediaId)
        assertEquals(598,player.mediaItemCount)
        assertEquals(301,player.currentMediaItemIndex)
        assertEquals(rows.filterNot { it.id.startsWith(b.tag + ":") }.map { it.id },
            (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
    }

    @Test fun highlightingDoesNotRequireAnHttpCoverOrBorrowAnUnrelatedRow() {
        play(song.copy(artwork = "file:///cached.png"))
        val original = model.api!!
        assertEquals(song.id,model.browsingCurrentId)
        model.selectMode(SourceMode.ALL)
        assertEquals(original.tag + ":" + song.id,model.browsingCurrentId)
        aggregate(all.saved.drop(1))
        assertNull(model.browsingCurrentId)
        assertEquals(original.tag + ":" + song.id,model.scopedCurrentId)
    }
}
