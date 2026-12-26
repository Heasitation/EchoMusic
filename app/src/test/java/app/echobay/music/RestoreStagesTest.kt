@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.echobay.music

import java.io.DataInputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RestoreStagesTest {
    @Test fun defaultSharingPreservesNonemptyMetadataAndLegacyRows() {
        val song = Entry("id","title","artist","album",null,123,false,"FLAC","Audio",1)
        val rich = song.copy(genres = listOf("Jazz"),signal = TrackSignal("EAC3",rate = 48000,atmos = true),
            portalRoutes = listOf(PortalRoute("ep_1","线路一"),PortalRoute("ep_2","线路二")))
        val rows = packEntries(listOf(song,rich,song))
        rows.getJSONArray(2).apply { remove(15); remove(14) }
        val decoded = unpackEntries(rows)
        assertEquals(listOf(song,rich,song),decoded)
        assertSame(decoded[0].signal,decoded[2].signal)
        assertSame(decoded[0].genres,decoded[2].genres)
        assertSame(decoded[0].portalRoutes,decoded[2].portalRoutes)
    }

    @Test fun reusedRootDoesNotShareSessionsQualityOrLineSelection() {
        val account = Account("https://fixture.invalid/nested%20path/","demo","u","test","device")
        val api = Emby(account)
        val direct = api.stream("12","first",DIRECT_QUALITY)
        val line = "https://line.invalid/edge"
        api.applyLines(ServerLines(selected = line,extra = listOf(ServerLine(line,"alternate"))))
        assertEquals("line.invalid",api.url("Items").host)
        val auto = api.stream("34","second",AUTO_QUALITY)
        assertEquals("/nested%20path/emby/Audio/12/stream",direct.encodedPath)
        assertEquals("true",direct.queryParameter("Static"))
        assertEquals("first",direct.queryParameter("PlaySessionId"))
        assertEquals("fixture.invalid",auto.host)
        assertEquals("/nested%20path/emby/Audio/34/universal",auto.encodedPath)
        assertNull(auto.queryParameter("Static"))
        assertEquals("second",auto.queryParameter("PlaySessionId"))
        api.applyLines(ServerLines())
        assertEquals("fixture.invalid",api.url("Items").host)
        val other = Emby(account.copy(base = "https://other.invalid",user = "other"))
        assertEquals("other",other.stream("12","third",DIRECT_QUALITY).queryParameter("UserId"))
        assertEquals("other.invalid",other.url("Items").host)
    }

    private val sample = runCatching {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val method = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes",Long::class.javaPrimitiveType)
        val read: () -> Long = { method.invoke(bean,Thread.currentThread().id) as Long }
        read
    }.getOrNull()
    private fun allocated() = sample?.invoke() ?: 0L
    private fun used() = Runtime.getRuntime().run { totalMemory()-freeMemory() }

    @Test fun profileRestoreAndMediaConstruction() = runBlocking {
        val dir = Files.createTempDirectory("restore-stages").toFile()
        val key = SecretKeySpec(ByteArray(32) { 7 },"AES")
        val api = Emby(Account("https://fixture.invalid/music/","demo","u","test","device"))
        val owner = api.account.keyId
        val archive = resumeOwner(owner)
        val cache = LibraryCache(dir) { key }
        val input = object : AbstractList<Entry>() {
            override val size = 50000
            override fun get(index: Int) = Entry("${index/2}","Track ${index/2}","artist","",null,180000,false,"FLAC","Audio",1)
        }
        try {
            assertTrue(cache.writeIndex(archive,input,stamp = "fixture"))
            cache.write(owner,resumeQuery,ShelfSnapshot(input.subList(24990,25040),emptyList(),50,
                cursor = 10,queueCursor = 25000,queueStamp = "fixture",positionMs = 4321))
            // Mirror the authenticated chunk reader on this thread for allocation attribution.
            // Always validate against the real restore path below.
            val bytes = LongArray(3)
            val file = dir.walk().single { it.extension == "idx" }
            DataInputStream(file.inputStream().buffered()).use { stream ->
                val stamp = stream.readUTF()
                val count = stream.readInt()
                assertEquals(input.size,count)
                var offset = 0
                while (offset < count) {
                    val start = allocated()
                    val length = stream.readInt()
                    require(length in 16..(8*1024*1024))
                    val iv = ByteArray(12).also(stream::readFully)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,iv))
                    cipher.updateAAD("songs-v1:$archive:$stamp:$count:$offset".toByteArray())
                    val payload = cipher.doFinal(ByteArray(length).also(stream::readFully))
                    val decrypted = allocated()
                    val json = JSONArray(String(payload,Charsets.UTF_8))
                    val parsed = allocated()
                    val chunk = unpackEntries(json)
                    bytes[0] += decrypted-start
                    bytes[1] += parsed-decrypted
                    bytes[2] += allocated()-parsed
                    assertEquals(minOf(300,count-offset),chunk.size)
                    chunk.forEachIndexed { i,row -> assertEquals(input[offset+i],row) }
                    offset += chunk.size
                }
                assertEquals(-1,stream.read())
            }
            System.gc()
            val base = used()
            val peak = AtomicLong(base)
            val done = AtomicBoolean()
            val sampler = kotlin.concurrent.thread(isDaemon = true) {
                while (!done.get()) {
                    peak.updateAndGet { maxOf(it,used()) }
                    Thread.sleep(5)
                }
            }
            try {
                val restored = checkNotNull(cache.restoreQueue(owner))
                val restorePeak = maxOf(peak.get(),used())-base
                assertEquals(input,restored.items)
                assertEquals(25000,restored.cursor)
                assertEquals(4321L,restored.positionMs)
                assertNull(cache.restoreQueue("other"))
                System.gc()
                val beforeMedia = used()
                peak.set(beforeMedia)
                val before = allocated()
                val media = restored.items.map { api.media(it,DIRECT_QUALITY) }
                val mapping = allocated()-before
                val mediaPeak = maxOf(peak.get(),used())-beforeMedia
                System.gc()
                val live = (used()-beforeMedia).coerceAtLeast(0)
                assertEquals(50000,media.size)
                media.forEachIndexed { i,item -> assertEquals(restored.items[i].id,item.mediaId) }
                // Chunk allocations, restore peak, restored live delta, mapping allocations, mapping peak and live delta.
                println("RESTORE_SAMPLE ${bytes.joinToString(" ")} $restorePeak ${(beforeMedia-base).coerceAtLeast(0)} $mapping $mediaPeak $live")
            } finally {
                done.set(true)
                sampler.join()
            }
        } finally { dir.deleteRecursively() }
    }
}
