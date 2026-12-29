// NEW: peers on the tailnet (docs/specs/door-network.md, "7. Peers on the tailnet", Dec 21, 2026). The one way splice
// asks Tailscale who a machine is: its own CLI, run with a fixed argv and no shell, an empty environment beside HOME,
// at most a couple of seconds, and its JSON answer read whole or not at all. `tailscale whois --json <ip>` says who
// holds a tailnet address (the node, its tags and its owner), and `tailscale status --json --peers=false` says who
// this machine is. Nothing here decides anything: TailnetIdentity reads these answers, and TailnetOwnerCheck decides.
package splice.share.server

import kotlinx.serialization.json.JsonObject
import splice.core.config.UserHome
import splice.core.json.SpliceJson
import splice.core.process.ProcessTree
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What one run of the Tailscale CLI came to: its JSON answer, or why there is none, in words a person can act on. */
public sealed class TailscaleReply {
    /** The CLI answered with exit 0 and one JSON object. */
    public data class Answered(val json: JsonObject) : TailscaleReply()

    /** No answer to read: the CLI is missing, failed, timed out, or answered something that is not JSON. */
    public data class Failed(val reason: String) : TailscaleReply()
}

/** Runs the Tailscale CLI with [args] after its own path, and reads its JSON answer. Tests fake this seam. */
public fun interface TailscaleCommand {
    public operator fun invoke(args: List<String>): TailscaleReply
}

/** The real CLI: found once where Tailscale installs it, run with a fixed argv, an environment holding only HOME, and
 *  a [timeoutMs] deadline. At most a few runs at a time, so a burst of requests cannot fork a process each. */
public class TailscaleCli(
    private val env: EnvReader,
    private val timeoutMs: Long = TAILSCALE_TIMEOUT_MS,
    /** Where the CLI is looked for after PATH; the platform's install places by default. */
    private val places: List<String> = TAILSCALE_PLACES,
) : TailscaleCommand {
    private val runs = Semaphore(TAILSCALE_PARALLEL_RUNS)

    @Volatile
    private var found: String? = null

    override fun invoke(args: List<String>): TailscaleReply {
        val cli = located() ?: return TailscaleReply.Failed(TAILSCALE_MISSING)
        if (!runs.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
            return TailscaleReply.Failed("timed out after $timeoutMs ms waiting for an open Tailscale lookup slot")
        }
        return try {
            run(listOf(cli) + args, args.firstOrNull().orEmpty())
        } finally {
            runs.release()
        }
    }

    /** The CLI's absolute path: the first executable `tailscale` on PATH, else the first install place that holds
     *  one. Kept once found; looked for again while it is not. */
    private fun located(): String? {
        found?.let { return it }
        val onPath = env("PATH").orEmpty().split(':').filter { it.startsWith("/") }.map { "$it/tailscale" }
        val cli = (onPath + places).firstOrNull { place ->
            val path = Path.of(place)
            Files.isRegularFile(path) && Files.isExecutable(path)
        }
        found = cli
        return cli
    }

    private fun run(argv: List<String>, verb: String): TailscaleReply {
        val context = ProcessContext(environment = mapOf("HOME" to UserHome.dir(env).toString()), inherit = false)
        val process = try {
            ProcessRunner().pipe(argv, context, input = ProcessBuilder.Redirect.from(Path.of(NULL_DEVICE).toFile()))
        } catch (failure: IOException) {
            HandledFailures.record("share.tailscale.start", failure)
            return TailscaleReply.Failed("the Tailscale CLI could not start; is Tailscale installed here?")
        }
        val output = FutureTask { process.inputStream.use { it.readNBytes(TAILSCALE_MAX_ANSWER_BYTES + 1) } }
        Thread.ofVirtual().start(output)
        return try {
            answered(process, output, verb)
        } catch (failure: TimeoutException) {
            HandledFailures.record("share.tailscale.timeout", failure)
            timedOut(verb)
        } catch (failure: ExecutionException) {
            HandledFailures.record("share.tailscale.read", failure)
            TailscaleReply.Failed("tailscale $verb's answer could not be read")
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
            output.cancel(true)
        }
    }

    /** The CLI's answer once it has exited within the deadline: its JSON object, or why not. */
    private fun answered(process: Process, output: FutureTask<ByteArray>, verb: String): TailscaleReply {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val bytes = output.get(timeoutMs, TimeUnit.MILLISECONDS)
        // Said before the exit is looked at: a CLI cut off in the middle of its answer fails for that alone.
        if (bytes.size > TAILSCALE_MAX_ANSWER_BYTES) {
            return TailscaleReply.Failed("tailscale $verb answered too much to read")
        }
        if (!process.waitFor(end - System.nanoTime(), TimeUnit.NANOSECONDS)) return timedOut(verb)
        val json = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, bytes.decodeToString())
        return when {
            process.exitValue() != 0 ->
                TailscaleReply.Failed("tailscale $verb failed (exit ${process.exitValue()}); is Tailscale up here?")
            json == null -> TailscaleReply.Failed("tailscale $verb answered something that is not JSON")
            else -> TailscaleReply.Answered(json)
        }
    }

    private fun timedOut(verb: String): TailscaleReply =
        TailscaleReply.Failed("tailscale $verb did not answer within $timeoutMs ms")
}

/** Why there is no Tailscale identity at all on a machine without the CLI. */
internal const val TAILSCALE_MISSING: String =
    "the tailscale CLI is not installed here (looked on PATH, in /usr/bin and in /Applications/Tailscale.app)"

// why: whois and status answer from tailscaled's memory in milliseconds; two seconds covers a loaded machine and still
// answers a stuck daemon before the sender's own timeout.
private const val TAILSCALE_TIMEOUT_MS = 2_000L

// why: a few lookups at once serve every real burst of peer messages; more would only fork processes for a flood.
private const val TAILSCALE_PARALLEL_RUNS = 4

// why: `status --peers=false` and `whois` answer a few KiB; a MiB is far past either and still bounded.
private const val TAILSCALE_MAX_ANSWER_BYTES = 1_048_576

// why: the CLI reads nothing, so its stdin is the null device and it can never wait on the daemon's own stdin.
private const val NULL_DEVICE = "/dev/null"

// why: where Tailscale installs its CLI when PATH does not name it: the Mac app's own binary, Homebrew's two prefixes,
// and the Linux packages' /usr/bin and /usr/local/bin.
private val TAILSCALE_PLACES = listOf(
    "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
    "/opt/homebrew/bin/tailscale",
    "/usr/local/bin/tailscale",
    "/usr/bin/tailscale",
)
