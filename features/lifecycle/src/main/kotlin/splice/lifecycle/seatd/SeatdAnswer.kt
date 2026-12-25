// NEW: what a seatd says of itself. splice accepts any seatd that can do what splice uses it for, so it asks the
// program (`seatd version --json`) instead of matching the file it once downloaded. A seatd that lists what its build
// can do is read from that list; an older one is read from its running daemon; one that says neither is not judged.
package splice.lifecycle.seatd

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.process.ProcessOutcome
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStdin
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** [version] and [commit] name the build and [protocol] the wire it speaks. [capabilities] is null when neither the
 *  build nor a running daemon listed any. [daemonCapabilities] is what the running daemon offers, null
 *  when none answered. */
public data class SeatdAnswer(
    val version: String,
    val commit: String?,
    val protocol: Int?,
    val capabilities: Set<String>?,
    val daemonCapabilities: Set<String>? = null,
) {
    /** What splice uses that this seatd did not list; empty when it has it all, and when it listed nothing. */
    public fun lacking(): List<String> = capabilities?.let { has -> SEATD_USED.filterNot(has::contains) }.orEmpty()

    /** This seatd is from before the oldest splice works with ([SEATD_OLDEST]). Read from what it can do, never from
     *  its version: a build of seatd's main branch keeps the last release's number. */
    public val outdated: Boolean get() = predates(capabilities)

    /** The daemon still runs a build from before it, whatever the program on disk is. */
    public val daemonOutdated: Boolean get() = predates(daemonCapabilities)

    private fun predates(has: Set<String>?): Boolean = has != null && SEATD_OLDEST_MARK !in has
}

/** Asks one seatd program about itself. */
public fun interface SeatdAsking {
    /** Null when the program did not answer as a seatd does. */
    public fun ask(seatd: Path): SeatdAnswer?
}

/** Runs `seatd version --json`, which answers with no daemon running and never changes anything. */
public class SeatdAsk : SeatdAsking {
    private val runner = ProcessRunner()

    override fun ask(seatd: Path): SeatdAnswer? {
        val request = ProcessRequest(
            command = listOf(seatd.toString(), "version", "--json"),
            timeoutMs = TimeUnit.SECONDS.toMillis(ANSWER_WAIT_SECONDS),
            stdin = ProcessStdin.CLOSE,
            killProcessTree = true,
            drainTimeoutMs = ANSWER_READ_MS,
        )
        return when (val outcome = runner.run(request)) {
            is ProcessOutcome.Exited -> read(outcome.stdout)
            is ProcessOutcome.TimedOut -> {
                outcome.cause?.let { HandledFailures.record("seatd_ask.drain", it) }
                null
            }
            is ProcessOutcome.Failed -> {
                HandledFailures.record("seatd_ask.run", outcome.cause)
                null
            }
        }
    }

    private fun read(said: String): SeatdAnswer? {
        val result = JsonScalars.objectOrNull(Json, said)?.get("result") as? JsonObject
        val version = JsonScalars.str(result, "version") ?: return null
        val daemon = names(result?.get("daemon") as? JsonObject, "capabilities")
        return SeatdAnswer(
            version = version,
            commit = JsonScalars.str(result, "commit"),
            protocol = JsonScalars.int(result, "protocol"),
            capabilities = names(result, "capabilities") ?: daemon,
            daemonCapabilities = daemon,
        )
    }

    private fun names(from: JsonObject?, key: String): Set<String>? =
        (from?.get(key) as? JsonArray)?.mapNotNull(JsonScalars::str)?.toSet()
}

// What splice uses seatd for, by the names seatd's hello gives them: starting, stopping and resuming sessions
// (`splice session`, `splice launch claude`), reading their state, and the Code tab's sessions with their live model
// switch (`seatd-pipe`).
private val SEATD_USED = listOf("seat-lifecycle", "seat-status", "pipe-seats", "pipe-control")

// The last capability seatd gained before `seatd-pipe --agy`, which has none of its own. 0.2.0 does not list it.
private const val SEATD_OLDEST_MARK = "managed-launch-restore-v1"

// A seatd answers in well under a second; one that has not by now is not going to.
private const val ANSWER_WAIT_SECONDS = 5L

// The program has ended, so what it wrote is already in the pipe.
private const val ANSWER_READ_MS = 1_000L
