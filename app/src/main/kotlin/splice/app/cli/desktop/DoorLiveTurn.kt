// NEW: Nov 30, 2026 (0.7.0) — the live turn `splice add` and `splice setup` end on, through the Splice gateway. Heads
// are not supported, so there is no command of a provider's own to run: the check is one bounded turn on the door, sent
// as the terminal's `claude` sends one (its key, the model as /model names it), so it checks the path a session will
// take. Until then the check ran the head's linked command, which setup had just retired.
package splice.app.cli.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.cli.AdminSupport
import splice.app.desktop.lane.CLAUDE_ERROR_PREFIX
import splice.app.desktop.lane.TerminalKey
import splice.configuration.add.AddLiveResult
import splice.configuration.add.AddLiveTurn
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.PostReading
import splice.storage.config.StatePaths

/** [daemon] answers whether a daemon serves the control port, starting one when none does. The provider's own words
 *  stay out of the result, which may carry account details; a refusal the gateway words itself is said whole. */
internal class DoorLiveTurn(
    private val daemon: DaemonUp,
    private val timeoutMs: Int = LIVE_TIMEOUT_MS,
) : AddLiveTurn {
    private val json = Json { ignoreUnknownKeys = true }

    override fun invoke(provider: String, model: String, env: EnvReader): AddLiveResult {
        val port = AdminSupport.controlPort(env)
        if (!daemon.ensure(port)) return AddLiveResult(false, "the daemon isn't running and couldn't be started")
        val key = TerminalKey(StatePaths(envReader = env)) { line -> System.err.print(line) }.held.get()
        val url = "http://127.0.0.1:$port$DOOR_MESSAGES"
        return when (val read = ControlPlaneClient.post(url, key, body(model), timeoutMs)) {
            PostReading.NotConnected -> AddLiveResult(false, "the gateway didn't answer on port $port")
            PostReading.CutAfterSending -> AddLiveResult(false, "the gateway dropped the turn before it answered")
            is PostReading.Answered -> answered(read.reply.status, read.reply.body, model)
        }
    }

    private fun answered(status: Int, text: String, model: String): AddLiveResult {
        val reply = JsonScalars.objectOrNull(json, text)
        if (status != HttpStatus.OK) {
            val said = JsonScalars.str(reply?.get("error") as? JsonObject, "message")
                ?.takeIf { it.startsWith(CLAUDE_ERROR_PREFIX) }
                ?.let { ": $it" }
                .orEmpty()
            return AddLiveResult(false, "the gateway answered HTTP $status for $model$said")
        }
        val words = (reply?.get("content") as? JsonArray).orEmpty()
            .mapNotNull { block -> JsonScalars.str(block as? JsonObject, "text") }
            .joinToString(" ")
        return if (words.contains(ANSWER, ignoreCase = true)) {
            AddLiveResult(true, "the gateway answered a turn on $model")
        } else {
            AddLiveResult(false, "the gateway answered on $model without the requested word")
        }
    }

    private fun body(model: String): String = buildJsonObject {
        put("model", model)
        put("max_tokens", DOOR_CHECK_MAX_TOKENS)
        put("stream", false)
        put("system", "This is a connection check. Reply only to the prompt.")
        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", "Reply with the single word $ANSWER.")
                    },
                )
            },
        )
    }.toString()
}

/** Where `claude` on the gateway sends a turn, under the control port. */
private const val DOOR_MESSAGES = "/door/v1/messages"

/** The one word the check asks for. */
private const val ANSWER = "pong"

// why: a reasoning model spends output tokens before its answer; enough for one word after a short thought.
private const val DOOR_CHECK_MAX_TOKENS = 2048

// why: a first turn can wait on a cold sign-in refresh and a slow first token; two minutes, as the old check allowed.
private const val LIVE_TIMEOUT_MS = 120_000
