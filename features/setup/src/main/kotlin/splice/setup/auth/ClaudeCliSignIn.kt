// NEW: signin-e2e (signin-claude-cli) — `splice login <client-head>` runs the same Claude Code sign-in
// the console's Sign in runs: when the daemon is answering, it starts POST /api/auth/{head}/login,
// prints and opens the sign-in page Claude Code names, reads a pasted code from stdin when needed
// and submits it to /code; with no daemon to connect to, it runs NativeClaudeAuth directly in-process and persists into
// the real Claude account store.
package splice.setup.auth

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.auth.claude.NativeAuthLink
import splice.auth.claude.NativeClaudeAuthRun
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.oauth.BrowserOpener
import splice.oauth.SystemBrowserOpener
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

// why: polls the daemon's sign-in status four times a second so the browser URL and completion land promptly.
private const val SIGNIN_POLL_INTERVAL_MS = 250L

// why: caps how long `splice login <claude-head>` waits for a sign-in before giving up cleanly.
private const val MAX_SIGNIN_MS = 10L * 60L * 1000L

private const val DAEMON_SILENT =
    "splice: the daemon stopped answering, so the sign-in could not be followed; `splice status` says how it is"

private const val MAYBE_STARTED =
    "splice: the daemon did not answer, so the sign-in may have started there; `splice status` says how the daemon " +
        "is, and running this again starts a new sign-in"

internal class ClaudeCliSignIn(
    private val output: TerminalOutput,
    private val browser: BrowserOpener = SystemBrowserOpener(output),
    private val stdin: BufferedReader = BufferedReader(InputStreamReader(System.`in`)),
    private val ticker: Ticker = ProcessTicker(),
    private val client: ClaudeCliSignInClient = ClaudeCliSignInHttp(),
    private val localSignIn: LocalClaudeSignIn = LocalClaudeSignIn(),
    private val installation: TopologyStatePaths = TopologyStatePaths(),
) {
    /** Adds an account to the provider keyed [headKey], under [label] when one is given, else a name minted for it. */
    internal suspend fun login(headKey: String, topology: Topology, label: String? = null): Boolean {
        val paths = installation.of(topology)
        val port = installation.controlPort(topology, paths)
        val key = client.mgmtKey(paths.mgmtKeyFile)
        if (key == null) return runLocally(headKey, topology, paths, label)
        val at = DaemonSignIn("http://127.0.0.1:$port/api/auth", key, headKey)
        val body = buildJsonObject { label?.let { put("label", it) } }.toString()
        val started = client.post(at.start, key, body)
        return when {
            !started.sent -> runLocally(headKey, topology, paths, label)
            !started.answered -> followStarted(at)
            started.body != null -> followDaemon(at, started.body)
            else -> {
                output.line("splice: ${started.failure ?: "the daemon answered HTTP ${started.status}"}")
                false
            }
        }
    }

    /** Where the daemon at [base] holds the sign-in of the provider keyed [headKey]. */
    private class DaemonSignIn(private val base: String, val key: String, val headKey: String) {
        val start = "$base/$headKey/login"
        val open = "$base/logins"

        fun login(id: String): String = "$start/$id"
    }

    /** The request to start went out and no answer came back: the daemon may be signing in already, so a second
     *  sign-in is never begun beside it. The one it holds open is followed. */
    private suspend fun followStarted(at: DaemonSignIn): Boolean {
        val open = client.get(at.open, at.key).body?.get("logins") as? JsonArray
        val mine = open?.filterIsInstance<JsonObject>()?.lastOrNull { JsonScalars.str(it, "head") == at.headKey }
        if (mine != null) return followDaemon(at, mine)
        output.line(MAYBE_STARTED)
        return false
    }

    private suspend fun followDaemon(at: DaemonSignIn, initial: JsonObject): Boolean {
        val id = JsonScalars.str(initial, "id") ?: return reportFailure(initial)
        val tracker = PollTracker(at, id)
        var status: JsonObject? = initial
        val deadline = System.currentTimeMillis() + MAX_SIGNIN_MS
        while (System.currentTimeMillis() < deadline) {
            // A poll with no answer says nothing about the sign-in, which goes on in the daemon: it is asked again.
            if (status != null) {
                val terminal = checkTerminal(status)
                if (terminal != null) return terminal
                tracker.advance(status)
            }
            ticker.awaitTick(SIGNIN_POLL_INTERVAL_MS)
            val reply = client.get(at.login(id), at.key)
            if (reply.answered && reply.failure != null) {
                output.line("splice: ${reply.failure}")
                return false
            }
            status = reply.body.takeIf { reply.status < HttpStatus.INTERNAL_SERVER_ERROR }
        }
        output.line(if (status == null) DAEMON_SILENT else "splice: sign-in timed out")
        return false
    }

    /** How the sign-in ended, or null while it is open. "restarting" is signed in: the daemon answers no further and
     *  the next one holds the login. An answer with no state is the daemon refusing the poll. */
    private fun checkTerminal(status: JsonObject): Boolean? = when (JsonScalars.str(status, "state")) {
        "signed_in", "restarting", "live_after_restart" -> {
            val label = JsonScalars.str(status, "label")
            output.line(if (label != null) "splice: signed in as $label" else "splice: signed in")
            true
        }
        "failed", null -> reportFailure(status)
        else -> null
    }

    /** Asks for the page's code while the sign-in is polled. The terminal is read beside the polling, never in its
     *  way: a sign-in that ends in the browser ends here without a line typed. */
    private inner class PollTracker(private val at: DaemonSignIn, private val id: String) {
        private var announcedUrl: String? = null
        private var typed: FutureTask<String?>? = null
        private var done = false

        fun advance(status: JsonObject) {
            announceIfNew(status)
            val needsPaste = (status["paste_code"] as? JsonPrimitive)?.booleanOrNull == true
            val canPaste = needsPaste && !done
            if (canPaste && announcedUrl != null) takeCode()
        }

        private fun takeCode() {
            val asked = typed ?: ask().also { typed = it }
            if (!asked.isDone) return
            typed = null
            val line = asked.get()
            done = line == null || line.isNotEmpty() && submitPastedCode(line)
        }

        private fun ask(): FutureTask<String?> {
            output.line("Paste the code from the sign-in page:")
            val reading = FutureTask {
                Cancellables.runCatchingBestEffort { stdin.readLine() }
                    .onFailure { HandledFailures.record("cli.claude_sign_in.read_pasted_code", it) }
                    .getOrNull()?.trim()
            }
            Thread.ofVirtual().start(reading)
            return reading
        }

        private fun announceIfNew(status: JsonObject) {
            val url = JsonScalars.str(status, "browser_url") ?: JsonScalars.str(status, "verification_uri")
            if (url != null && url != announcedUrl) {
                announcedUrl = url
                announceLink(url)
            }
        }

        /** Whether the daemon took the code [line]; a refusal is said, and the next code is asked for. */
        private fun submitPastedCode(line: String): Boolean {
            val body = buildJsonObject { put("code", line) }.toString()
            val response = client.post("${at.login(id)}/code", at.key, body)
            if (response.ok) return true
            val detail = response.body?.let {
                JsonScalars.str(it, "error") ?: JsonScalars.str(it, "failure_reason") ?: JsonScalars.str(it, "reason")
            } ?: response.failure ?: "HTTP ${response.status}"
            output.line("splice: sign-in code rejected ($detail)")
            return false
        }
    }

    private suspend fun runLocally(headKey: String, topology: Topology, paths: StatePaths, label: String?): Boolean =
        when (val result = localSignIn.run(headKey, topology, paths, LocalSignInDriver(::driveLocal), label)) {
            is LocalSignInResult.SignedIn -> {
                output.line("splice: signed in as ${result.label}")
                true
            }
            is LocalSignInResult.Failed -> {
                output.line("splice: ${result.reason}")
                false
            }
        }

    private suspend fun driveLocal(run: NativeClaudeAuthRun): Boolean = run.use { child ->
        val prompted = AtomicBoolean(false)
        child.await { link: NativeAuthLink ->
            announceLink(link.url)
            if (link.pasteBack && prompted.compareAndSet(false, true)) {
                output.line("Paste the code from the sign-in page:")
                val line = Cancellables.runCatchingBestEffort { stdin.readLine() }
                    .onFailure { HandledFailures.record("cli.claude_sign_in.read_native_code", it) }
                    .getOrNull()?.trim().orEmpty()
                if (line.isNotEmpty() && !child.submit(line)) {
                    output.line("splice: Claude Code did not accept the pasted code")
                }
            }
        }
    }

    private fun announceLink(url: String) {
        output.line("Open this page to sign in:")
        output.line("  $url")
        browser.open(url)
    }

    private fun reportFailure(status: JsonObject): Boolean {
        val reason = JsonScalars.str(status, "failure_reason") ?: JsonScalars.str(status, "error")
        output.line(if (reason != null) "splice: $reason" else "splice: Claude sign-in did not complete")
        return false
    }
}
