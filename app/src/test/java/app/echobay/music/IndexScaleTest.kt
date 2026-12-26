package app.echobay.music

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IndexScaleTest {
    @Test fun stableTiesAndGridOffsetsKeepSelectionInTheOriginalQueue() {
        val input = rows(600).mapIndexed { i,song ->
            song.copy(title = when (i % 6) {
                0 -> "《风》"
                1 -> "Fly"
                2 -> "2026"
                3 -> "！"
                4 -> "A"
                else -> "周末"
            })
        }
        val original = input.toList()
        val collator = java.text.Collator.getInstance(java.util.Locale.SIMPLIFIED_CHINESE)
        val expected = listOf(setOf("A"),setOf("《风》","Fly"),setOf("周末"),setOf("2026","！"))
            .flatMap { titles -> input.filter { it.title in titles }.sortedWith { a,b -> collator.compare(a.title,b.title) } }
        for (grid in listOf(false,true)) {
            val result = letterIndex(input,grid)
            assertEquals(listOf("A","F","Z","#"),result.groups.map { it.letter })
            assertEquals(if (grid) listOf(0,51,152,203) else listOf(0,101,302,403),result.groups.map { it.row })
            expected.forEachIndexed { i,song -> assertSame(song,result.songs[i]) }
            assertEquals(original,input)
        }
    }

    @Test fun filteringReusesSongsAndRebuildsRailWithoutMissingSections() {
        val songs = listOf("A","Air","B","Cake","周末","2026").mapIndexed { i,title ->
            rows(1).single().copy(id="$i",title=title,artist=if (i%2==1) "Moon" else "",album=if (i==4) "moon" else "")
        }
        val index = letterIndex(songs,false)
        assertSame(index,importMatches(songs,index," "))
        for (term in listOf(" MooN ","air","missing","周")) {
            val expected = importMatches(songs,null,term)
            val actual = importMatches(songs,index,term)
            assertEquals(expected,actual)
            actual.songs.forEach { assertSame(songs[it.id.toInt()],it) }
        }
    }

    @Test fun cancellationStopsReadingSupersededRows() {
        val input = rows(20000)
        for (mode in listOf("merge","sort","filter")) {
            val job = kotlinx.coroutines.Job()
            var reads = 0
            val interrupted = object : AbstractList<Entry>() {
                override val size get() = input.size
                override fun get(index: Int): Entry {
                    if (++reads == 513) job.cancel()
                    return input[index]
                }
            }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                when (mode) {
                    "merge" -> recordings(interrupted,job)
                    "sort" -> letterIndex(interrupted,false,job)
                    else -> importMatches(interrupted,null,"风",job)
                }
            }
            assertTrue(reads in 513..769)
        }
    }

    private fun rows(n: Int) = List(n) { i ->
        val k = (i * 7919) % n
        Entry("$i","A海风 $k","艺术家 ${k%10}","",null,0,false,"","Audio",0)
    }

    @Test fun repeatedIndexAndFilter() {
        // Host JVM counters are optional and absent from Android's boot classpath.
        val sample = runCatching {
            val bean = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getThreadMXBean").invoke(null)
            val counter = Class.forName("com.sun.management.ThreadMXBean")
                .getMethod("getThreadAllocatedBytes",Long::class.javaPrimitiveType)
            val read: () -> Long = { counter.invoke(bean,Thread.currentThread().id) as Long }
            read
        }.getOrNull()
        fun allocated() = sample?.invoke() ?: 0L
        letterIndex(rows(1000),false)
        for (n in listOf(20000,50000)) {
            val input = rows(n)
            repeat(3) { iteration ->
                val before = allocated()
                val start = System.nanoTime()
                val index = letterIndex(input,false)
                val preview = index.songs.take(20)
                val sorted = System.nanoTime()
                val bytes = allocated() - before
                assertEquals(n,index.songs.size)
                assertEquals(20,preview.size)
                val filterStart = System.nanoTime()
                repeat(4) { i ->
                    val filtered = importMatches(input,null,"艺术家 $i")
                    assertEquals(n/10,filtered.songs.size)
                    assertTrue(filtered.songs.all { it.artist == "艺术家 $i" })
                }
                val filterUs = (System.nanoTime()-filterStart)/1000
                val reuseStart = System.nanoTime()
                repeat(4) { i ->
                    val filtered = importMatches(input,index,"艺术家 $i")
                    assertEquals(n/10,filtered.songs.size)
                    assertTrue(filtered.songs.all { it.artist == "艺术家 $i" })
                }
                val reuseUs = (System.nanoTime()-reuseStart)/1000
                // size, iteration, index + first 20 data rows (us), thread allocation bytes, four filters sorted vs reused (us)
                println("INDEX_SAMPLE $n $iteration ${(sorted-start)/1000} $bytes $filterUs $reuseUs")
            }
        }
    }
}
