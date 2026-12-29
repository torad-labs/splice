// NEW: a page over a busy day's settled trace copies the day's turn ids twice, the tally it counts from and the total
// over every file, never a third time for an end of file that holds nothing. Measured in a JVM of its own, so nothing
// else allocates on the thread that counts.
package splice.head.trace

import com.sun.management.ThreadMXBean
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.memory.HeapBudget
import splice.storage.DayFiles
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path

private const val COPIES_HEAD = "claudex"
private const val COPIES_TURNS = 100_000

// why: the tally is one copy and the total, a set grown to its size, about one and a quarter; the copy for an empty
// end of file was one and a fifth more.
private const val MOST_COPIES = 2.8

class TraceCensusCopiesTest {
    @Test
    fun `counting a settled day again copies its turn ids for the tally and the total alone`(@TempDir tmp: Path) {
        Files.newBufferedWriter(tmp.resolve("$COPIES_HEAD-2026-09-18.jsonl")).use { day ->
            repeat(COPIES_TURNS) {
                day.write("""{"kind":"turn","turn":"turn-$it","ts":1789725600000,"attempts":1,"outcome":"ok"}""" + "\n")
            }
        }
        val process = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Xmx512m",
            "-cp",
            System.getProperty("java.class.path"),
            CensusCopiesProbe::class.java.name,
            tmp.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val said = process.inputStream.bufferedReader().readText().trim()

        assertEquals(0, process.waitFor(), "the count failed: $said")
        val (allocated, oneCopy) = said.split(" ").map(String::toLong)
        val copies = allocated.toDouble() / oneCopy
        assertTrue(copies < MOST_COPIES, "allocated $allocated bytes, $copies copies of $oneCopy bytes")
    }
}

/** Run in a second JVM over the trace dir in args[0]: the bytes a count of an unchanged store allocated, then the
 *  bytes one copy of its turn ids takes. */
object CensusCopiesProbe {
    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private inline fun allocated(work: () -> Int): Long {
        val thread = Thread.currentThread().threadId()
        val before = bean.getThreadAllocatedBytes(thread)
        check(work() == COPIES_TURNS)
        return bean.getThreadAllocatedBytes(thread) - before
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val heap = HeapBudget(heapLimitBytes = Long.MAX_VALUE, budgetBytes = Long.MAX_VALUE / 4)
        val census = TraceCensus(Json { ignoreUnknownKeys = true }, processors = 1, heap = heap)
        val days = DayFiles(Path.of(args[0]), COPIES_HEAD)
        check(census.count(days).onDisk == COPIES_TURNS)
        val again = allocated { census.count(days).onDisk }
        val ids = List(COPIES_TURNS) { "turn-$it" }
        println("$again ${allocated { HashSet(ids).size }}")
    }
}
