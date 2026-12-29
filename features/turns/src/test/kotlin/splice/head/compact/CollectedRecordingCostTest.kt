// NEW: a streamed compaction of many small deltas, collected into one body for Claude Code's stream:false fallback. Each
// delta copied the whole text collected before it, so the body's cost grew with the square of its length.
package splice.head.compact

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import java.lang.management.ManagementFactory
import java.nio.file.Path

/** One-character deltas in the summary. Copying what came before at each would allocate 800 MB for the text alone. */
private const val DELTAS = 40_000

/** Half of that copying. Reading each frame once takes a fraction of it. */
private const val MOST_ALLOCATED = DELTAS.toLong() * DELTAS / 4

private const val OPENING = "The summary: "

class CollectedRecordingCostTest {
    @Test
    fun `a long summary of small deltas is collected whole without copying it at each one`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val time = VirtualTime(autoAdvance = true)
        val provider = ScriptedProvider(time)
        provider.start()
        val kept = FileCompactionRecordings(tmp.resolve("kept"))
        val head = CompactionHead.start(provider, tmp.resolve("head"), kept, time)
        try {
            provider.script(
                reply {
                    anthropicStart()
                    anthropicText(OPENING)
                    hold()
                    repeat(DELTAS) { anthropicText("x") }
                    anthropicEnd()
                },
            )
            val compaction = CompactionHead.compaction("compacting-session")
            head.leaveMidway(compaction, OPENING)
            provider.release()
            head.awaitLog("detached compaction finished")

            val before = allocated()
            val answer = head.client.send(compaction.copy(stream = false))
            val spent = allocated() - before

            val content = Json.parseToJsonElement(answer.body).jsonObject.getValue("content").jsonArray
            val text = content.single().jsonObject.getValue("text").jsonPrimitive.content
            assertEquals(OPENING + "x".repeat(DELTAS), text)
            assertEquals(1, provider.requests.size, "the body came from the recording")
            assertTrue(spent < MOST_ALLOCATED, "collecting $DELTAS deltas allocated $spent bytes")
        } finally {
            head.stop()
            time.close()
            provider.stop()
        }
    }

    /** What every thread of this JVM has allocated so far: the head answers on its own threads. */
    private fun allocated(): Long {
        val threads = ManagementFactory.getThreadMXBean() as? ThreadMXBean ?: error("the JVM counts no allocation")
        threads.isThreadAllocatedMemoryEnabled = true
        return threads.totalThreadAllocatedBytes
    }
}
