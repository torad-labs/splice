// NEW: v0.4.0 review — a Host refusal is said in the daemon log, once per name, and a page that loops
// through names cannot turn that into a flood.
package splice.core.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val MAX = 16
private const val CALLERS = 4
private const val ROUNDS = 5_000

/** How many names each of [ROUNDS] logs said, where [CALLERS] new names arrive at once for its last place. */
private fun namedWhenTheLastPlaceIsContested(): List<Int> {
    val said = List(ROUNDS) { ConcurrentLinkedQueue<String>() }
    val logs = said.map { lines -> ForeignHostLog("the control plane") { lines += it } }
    logs.forEach { log -> repeat(MAX - 1) { log.refused("n$it.attacker.example") } }
    val arrived = AtomicInteger()
    Executors.newFixedThreadPool(CALLERS).use { workers ->
        val callers = List(CALLERS) { caller ->
            workers.submit<Unit> {
                logs.forEachIndexed { round, log ->
                    arrived.incrementAndGet()
                    while (arrived.get() < (round + 1) * CALLERS) Thread.onSpinWait()
                    log.refused("late$caller.attacker.example")
                }
            }
        }
        callers.forEach { it.get() }
    }
    return said.map { lines -> lines.count { "naming Host" in it } }
}

class ForeignHostLogTest {

    private val lines = mutableListOf<String>()
    private val foreignHosts = ForeignHostLog("the control plane") { lines += it }

    // v0.4.0 review round 2: past the cap the log went quiet for the daemon's lifetime, so 17 refusals and
    // 17 million read the same. The rest are counted, and the count is said each time it doubles — about
    // log2(n) lines, however long a page loops.
    @Test
    fun `past the cap the refusals are counted, said at each doubling`() {
        repeat(MAX + 1000) { foreignHosts.refused("n$it.attacker.example") }

        val counts = lines.drop(MAX + 1)
        val said = counts.map { Regex("refused (\\d+) requests past").find(it)?.groupValues?.get(1)?.toLong() }
        assertEquals(listOf(2L, 4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L), said, counts.toString())
        assertTrue(counts.last().contains("again at 1024"), counts.last())
        assertEquals(setOf(MAX), namedWhenTheLastPlaceIsContested().toSet(), "names said by a log the cap bounds")
    }

    @Test
    fun `a Host cannot forge a second log line`() {
        foreignHosts.refused("evil.example\n[auth] forged")

        assertEquals(1, lines.size)
        assertFalse(lines.single().trimEnd('\n').contains('\n'), lines.single())
    }
}
