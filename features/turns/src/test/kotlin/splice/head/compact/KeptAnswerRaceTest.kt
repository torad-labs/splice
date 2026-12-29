// NEW: one compaction finished by two heads over one folder at the same moment, as a retiring daemon and the next one
// can. Each writes its answer and then clears the others kept for the compaction: each took the other's away, nothing
// was left, and the retry paid for the summary again.
package splice.head.compact

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.WallClock
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/** The two writes meet at a moment only the file system decides, so the test makes them meet this many times. */
private const val ROUNDS = 10

/** How long a write waits for the other one, in real time, before it goes on alone. */
private const val MEET_MS = 1_000L

/** How long a head that finished waits for the other to finish too, in real time: past it the test fails. */
private const val FINISH_S = 60L

private const val SUMMARY = "the summary"

class KeptAnswerRaceTest {
    @Test
    fun `two heads that finish one compaction at the same moment leave its answer for the retry`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val answers = (1..ROUNDS).map { round -> retriedAnswer(tmp.resolve("round-$round")) }

        assertEquals(List(ROUNDS) { SUMMARY }, answers, "each retry reads the summary already made")
    }

    /** What the next daemon answers the retry with, once two heads finished the compaction together. */
    private suspend fun retriedAnswer(dir: Path): String {
        val time = VirtualTime(autoAdvance = true)
        val provider = ScriptedProvider(time)
        provider.start()
        val kept = dir.resolve("kept")
        val together = CyclicBarrier(2)
        val retiring = CompactionHead.start(provider, dir.resolve("retiring"), meeting(kept, together), time)
        val next = CompactionHead.start(provider, dir.resolve("next"), meeting(kept, together), time)
        val later = CompactionHead.start(provider, dir.resolve("later"), FileCompactionRecordings(kept), time)
        try {
            val compaction = CompactionHead.compaction("compacting-session")
            val finish = CompletableDeferred<Unit>()
            val driven = reply { anthropicStart(); anthropicText(SUMMARY); awaitSignal(finish); anthropicEnd() }
            provider.script(driven, driven, reply { anthropicAnswer("summarized again") })
            retiring.leaveMidway(compaction, SUMMARY)
            next.leaveMidway(compaction, SUMMARY)
            finish.complete(Unit)
            retiring.awaitLog("detached compaction finished")
            next.awaitLog("detached compaction finished")

            return later.client.send(compaction).text
        } finally {
            listOf(retiring, next, later).forEach { it.stop() }
            time.close()
            provider.stop()
        }
    }

    /** Answers kept in [kept] by a writer that starts with the other one, and dates its file once both are written. */
    private fun meeting(kept: Path, together: CyclicBarrier) = FileCompactionRecordings(
        kept,
        now = WallClock {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MEET_MS)
            while (written(kept) < 2 && System.nanoTime() < deadline) Thread.onSpinWait()
            System.currentTimeMillis()
        },
        keeping = KeepingRecordings {
            together.await(FINISH_S, TimeUnit.SECONDS)
            true
        },
    )

    private fun written(kept: Path): Int = Files.newDirectoryStream(kept, "*.json").use { it.count() }
}
