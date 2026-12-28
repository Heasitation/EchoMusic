package app.echobay.music

import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CacheCommitTest {
    private val song = Entry("7","Old","Singer","Album",null,42000,false,"FLAC","Audio",1)
    private val snapshot = ShelfSnapshot(listOf(song),emptyList(),1,positionMs = 12345)
    private fun cache(dir: File) = LibraryCache(dir) { SecretKeySpec(ByteArray(32) { 9 },"AES") }

    @Test fun oversizedLastChunkCannotReplaceValidIndex() = runBlocking {
        val dir = Files.createTempDirectory("index-limit").toFile()
        try {
            val store = cache(dir)
            assertTrue(store.writeIndex("one",listOf(song),stamp = "old"))
            assertTrue(store.writeIndex("two",emptyList()))
            val longTitle = "x".repeat(28000)
            val rows = List(600) { song.copy(id = "$it",title = if (it < 300) "ok" else longTitle) }
            val saved = store.writeIndex("one",rows,stamp = "new")
            val restarted = cache(dir)
            assertEquals(listOf(song),restarted.readIndex("one","old"))
            assertFalse(saved)
            assertEquals(1,restarted.readIndexCount("one"))
            assertEquals(0,restarted.readIndexCount("two"))
            assertFalse(dir.walk().any { it.extension == "tmp" })
            assertTrue(restarted.writeIndex("one",rows.take(300),stamp = "retry"))
            assertEquals(300,cache(dir).readIndexCount("one"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun browsingAlbumsDoesNotEvictQueueOrShuffleOrder() = runBlocking {
        val dir = Files.createTempDirectory("shelf-limit").toFile()
        try {
            val store = cache(dir)
            val shuffle = snapshot.copy(shuffleOrder = listOf(0))
            store.write("one",resumeQuery,snapshot)
            store.write("one",orderQuery,shuffle)
            val folder = File(dir,digest("one"))
            folder.listFiles()!!.forEach { check(it.setLastModified(System.currentTimeMillis()-60000)) }
            repeat(40) { store.write("one",Query(Kind.ALBUM,"$it"),snapshot) }
            val restarted = cache(dir)
            assertEquals(snapshot,restarted.read("one",resumeQuery))
            assertEquals(shuffle,restarted.read("one",orderQuery))
            assertNull(restarted.read("two",resumeQuery))
            assertEquals(36,folder.listFiles()!!.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun failedRenameDoesNotEvictAnotherPageAndCanBeRetried() = runBlocking {
        val dir = Files.createTempDirectory("shelf-rename").toFile()
        try {
            val store = cache(dir)
            val owner = "one"
            val query = Query(Kind.ALBUM,"blocked")
            val folder = File(dir,digest(owner))
            repeat(36) { store.write(owner,Query(Kind.ALBUM,"$it"),snapshot) }
            val target = File(folder,digest("music-v2:${query.kind}:${query.key}"))
            check(target.mkdir())
            File(target,"block").writeText("test")
            store.write(owner,query,snapshot)
            assertFalse(File(folder,target.name+".tmp").exists())
            assertEquals(36,folder.listFiles()!!.count { it.isFile })
            check(target.deleteRecursively())
            store.write(owner,query,snapshot)
            assertEquals(snapshot,cache(dir).read(owner,query))
            assertEquals(36,folder.listFiles()!!.size)
        } finally { dir.deleteRecursively() }
    }
}
