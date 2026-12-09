// NEW: what a seatd says of itself. splice accepts any seatd that can do what splice uses it for, so it asks the
// program (`seatd version --json`) instead of matching the file it once downloaded. A seatd that lists what its build
// can do is read from that list; an older one is read from its running daemon; one that says neither is not judged.
package splice.lifecycle.seatd

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.process.ProcessTree
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** [version] and [commit] name the build and [protocol] the wire it speaks. [capabilities] is null when neither the
 *  build nor a running daemon listed any. */
public data class SeatdAnswer(
    val version: String,
    val commit: String?,
    val protocol: Int?,
    val capabilities: Set<String>?,
) {
    /** What splice uses that this seatd did not list; empty when it has it all, and when it listed nothing. */
    public fun lacking(): List<String> = capabilities?.let { has -> SEATD_USED.filterNot(has::contains) }.orEmpty()
}

/** Asks one seatd program about itself. */
public fun interface SeatdAsking {
    /** Null when the program did not answer as a seatd does. */
    public fun ask(seatd: Path): SeatdAnswer?
}

/** Runs `seatd version --json`, which answers with no daemon running and never changes anything. */
public class SeatdAsk : SeatdAsking {
    override fun ask(seatd: Path): SeatdAnswer? = try {
        val process = ProcessBuilder(seatd.toString(), "version", "--json")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        process.outputStream.close()
        said(process)?.let(::read)
    } catch (failure: IOException) {
        HandledFailures.record("seatd_ask.run", failure)
        null
    }

    /** What the program wrote, or null when it did not end in time. The read has its own bound and its own thread: a
     *  program that leaves something running behind it holds the pipe open past its own exit. Whatever is still alive
     *  at the end is ended, the program's children with it. */
    private fun said(process: Process): String? {
        val reading = FutureTask { process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
        Thread.ofVirtual().start(reading)
        return try {
            val ended = process.waitFor(ANSWER_WAIT_SECONDS, TimeUnit.SECONDS)
            if (ended) reading.get(ANSWER_READ_MS, TimeUnit.MILLISECONDS) else null
        } catch (failure: TimeoutException) {
            HandledFailures.record("seatd_ask.drain", failure)
            null
        } catch (failure: ExecutionException) {
            HandledFailures.record("seatd_ask.read_answer", failure)
            null
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
            reading.cancel(true)
        }
    }

    private fun read(said: String): SeatdAnswer? {
        val result = JsonScalars.objectOrNull(Json, said)?.get("result") as? JsonObject
        val version = JsonScalars.str(result, "version") ?: return null
        return SeatdAnswer(
            version = version,
            commit = JsonScalars.str(result, "commit"),
            protocol = JsonScalars.int(result, "protocol"),
            capabilities = names(result, "capabilities") ?: names(result?.get("daemon") as? JsonObject, "capabilities"),
        )
    }

    private fun names(from: JsonObject?, key: String): Set<String>? =
        (from?.get(key) as? JsonArray)?.mapNotNull(JsonScalars::str)?.toSet()
}

// What splice uses seatd for, by the names seatd's hello gives them: starting, stopping and resuming sessions
// (`splice session`, `splice launch claude`), reading their state, and the Code tab's sessions with their live model
// switch (`seatd-pipe`).
private val SEATD_USED = listOf("seat-lifecycle", "seat-status", "pipe-seats", "pipe-control")

// A seatd answers in well under a second; one that has not by now is not going to.
private const val ANSWER_WAIT_SECONDS = 5L

// The program has ended, so what it wrote is already in the pipe.
private const val ANSWER_READ_MS = 1_000L
