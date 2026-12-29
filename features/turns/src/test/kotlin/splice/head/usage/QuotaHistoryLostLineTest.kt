// The quota history has a line for each change of a plan's reading. A change whose line could not be written was taken
// as written: every later answer with the same reading looked like a repeat, so the history never held that change, even
// long after the disk took writes again.
package splice.head.usage

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.usage.QuotaJson
import splice.core.util.LogSink
import splice.head.headDeps
import splice.head.quotaFor
import splice.head.scripted.reply
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class QuotaHistoryLostLineTest {
    @Test
    fun `a change whose line was lost is written when the plan is read the same again`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val latest = tmp.resolve("booked-quota.json")
        // A folder under the history's name: every write to it fails.
        val history = Files.createDirectory(tmp.resolve("booked-quota-history.jsonl"))
        val said = CopyOnWriteArrayList<String>()
        val quota = QuotaTracker(latest, history = QuotaHistory(latest, "primary", LogSink { said += it }))

        withBookedHead(headDeps(tmp).copy(quotaBundle = quotaFor(quota, null))) {
            provider.script(
                reply {
                    header("anthropic-ratelimit-unified-5h-utilization", "0.75")
                    header("anthropic-ratelimit-unified-5h-reset", "${System.currentTimeMillis() / 1_000 + 3_600}")
                    responsesAnswer("Done.")
                },
            )
            repeat(3) { turn() }
            assertEquals(1, said.size, "a history that cannot be written is said once and not at every turn: $said")

            Files.delete(history)
            repeat(2) { turn() }
        }

        val used = Files.readAllLines(history).map { line ->
            val reading = Json.parseToJsonElement(line).jsonObject.getValue("reading")
            QuotaJson().decode(reading.toString())?.fiveHour?.usedPercent
        }
        assertEquals(listOf(75.0), used, "the change is in the history, once")
    }
}
