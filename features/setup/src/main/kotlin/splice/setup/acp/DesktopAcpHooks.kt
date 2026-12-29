// NEW: bridges `splice desktop acp`'s in-process hooks to Splice Console Accounts (`/login`) and the local
// daemon's door hook routes (`POST /hooks/resume/door` for Teams cwd rule-binding and `POST /hooks/foreground/door`
// for foreground tool tracking). Best-effort and non-blocking: never writes to stdout (Desktop's stream-json wire),
// never blocks on cold daemon startup, and never reads or writes `~/.gemini`.
package splice.setup.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.resume.STARTUP_SOURCE
import splice.core.client.DOOR_HOOK_KEY
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.core.client.FOREGROUND_OWNER_HEADER
import splice.core.client.FOREGROUND_OWNER_LENGTH
import splice.core.client.ForegroundToolActivity
import splice.core.client.ForegroundToolCall
import splice.core.client.ForegroundToolPhase
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.LocalDaemon
import splice.oauth.BrowserOpener
import splice.oauth.SystemBrowserOpener
import splice.provider.antigravity.hooks.AcpLoginOpener
import splice.provider.antigravity.hooks.AcpSessionHooks
import splice.provider.antigravity.hooks.AcpSessionStart
import splice.setup.status.ConsoleCommand
import splice.setup.status.ConsoleOpened
import splice.topology.TopologyStatePaths
import java.util.UUID

/** Builds [AcpSessionHooks] for a live `splice desktop acp` process under [env]. [provider] is the splice provider the
 *  harness runs on, whose Teams rules bind first; null for a harness that runs on none, bound by the door's rules. */
internal class DesktopAcpHooks(
    private val env: EnvReader,
    private val scope: CoroutineScope,
    private val log: LogSink,
    private val provider: String?,
    private val browser: BrowserOpener = SystemBrowserOpener { log("[acp-login] $it\n") },
) {
    private val local = LocalDaemon(env) { log("$it\n") }

    fun build(): AcpSessionHooks {
        val owner = env(FOREGROUND_OWNER_ENV)
            ?.takeIf { it.length == FOREGROUND_OWNER_LENGTH }
            ?: UUID.randomUUID().toString()
        return AcpSessionHooks(
            login = AcpLoginOpener { openConsoleAccounts() },
            sessionStart = AcpSessionStart { id, cwd -> notifyStart(id, cwd, owner) },
            foreground = ForegroundToolActivity { call -> notifyForeground(call) },
            foregroundOwner = owner,
        )
    }

    /** Opens Console Accounts against an already-running daemon without ever printing to stdout or cold-starting. */
    private fun openConsoleAccounts(): String {
        val lines = mutableListOf<String>()
        val opened = Cancellables.runCatchingBestEffort {
            val port = local.controlPort()
            val stateDir = TopologyStatePaths(env).current().stateDir
            ConsoleCommand(browser, TerminalOutput { lines += it })
                .openOn(port, local.mgmtKey(), stateDir, openBrowser = true)
        }.onFailure { failure ->
            HandledFailures.record("desktop.acp.open_console", failure, log)
        }.getOrDefault(ConsoleOpened.NOTHING)
        return if (opened == ConsoleOpened.BROWSER) {
            "Opened Splice Console's Accounts page in your browser. " +
                "Sign in or manage accounts there; nothing was sent to the model."
        } else {
            val detail = lines.joinToString(" ").ifBlank { "could not reach the splice daemon or open a browser" }
            "Splice Console's Accounts page did not open ($detail). " +
                "Run `splice console` in a terminal to open it; nothing was sent to the model."
        }
    }

    private fun notifyStart(sessionId: String, cwd: String, owner: String) {
        val body = JsonWire.string(
            buildJsonObject {
                put("session_id", sessionId)
                put("cwd", cwd)
                put("source", STARTUP_SOURCE)
                if (provider != null) put("provider", provider)
            },
        )
        postAsync("/hooks/resume/$DOOR_HOOK_KEY", body, owner)
    }

    private fun notifyForeground(call: ForegroundToolCall) {
        val phase = when (call.phase) {
            ForegroundToolPhase.SESSION_START -> "session_start"
            ForegroundToolPhase.START -> "start"
            ForegroundToolPhase.END -> "end"
            ForegroundToolPhase.SESSION_END -> "session_end"
        }
        val body = JsonWire.string(
            buildJsonObject {
                put("session_id", call.sessionId)
                if (call.toolUseId == null) put("tool_use_id", JsonNull) else put("tool_use_id", call.toolUseId)
                put("phase", phase)
            },
        )
        postAsync("/hooks/foreground/$DOOR_HOOK_KEY", body, call.owner)
    }

    private fun postAsync(path: String, body: String, owner: String) {
        scope.launch {
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable {
                    val key = local.key()
                        ?: return@runCatchingCancellable
                    val port = local.controlPort()
                    ControlPlaneClient.postWithHeaders(
                        "http://127.0.0.1:$port$path",
                        key,
                        body,
                        ACP_HOOK_TIMEOUT_MS,
                        mapOf(FOREGROUND_OWNER_HEADER to owner),
                    )
                },
                "desktop.acp.post_hook",
                log,
            )
        }
    }
}

// why: best-effort loopback hook POST bounded at 1s so a busy daemon never stalls an ACP background job.
private const val ACP_HOOK_TIMEOUT_MS = 1_000
