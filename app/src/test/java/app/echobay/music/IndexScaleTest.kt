package app.echobay.music

import java.lang.management.ManagementFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IndexScaleTest {
    private fun rows(n: Int) = List(n) { i ->
        val k = (i * 7919) % n
        Entry("$i","A海风 $k","艺术家 ${k%10}","",null,0,false,"","Audio",0)
    }

    @Test fun repeatedIndexAndFilter() {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val thread = Thread.currentThread().id
        fun allocated() = bean?.takeIf { it.isThreadAllocatedMemoryEnabled }?.getThreadAllocatedBytes(thread) ?: 0L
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
                    val filtered = letterIndex(input.filter { it.artist == "艺术家 $i" },false)
                    assertEquals(n/10,filtered.songs.size)
                    assertTrue(filtered.songs.all { it.artist == "艺术家 $i" })
                }
                val filterUs = (System.nanoTime()-filterStart)/1000
                // size, iteration, index + first 20 data rows (us), thread allocation bytes, four filters (us)
                println("INDEX_SAMPLE $n $iteration ${(sorted-start)/1000} $bytes $filterUs")
            }
        }
    }
}
