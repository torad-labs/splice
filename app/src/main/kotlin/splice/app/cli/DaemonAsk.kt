// NEW: what the verbs that ask the running daemon share (fallback, feed, limit-reset): the management key or the line
// that says there is none, a reply's JSON, the daemon's own sentence for a refusal, and a name in a route's path.
package splice.app.cli

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.daemonclient.LocalDaemon
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** [verb] names the command in a recorded failure, and [errors] takes the line a missing key is said on. */
internal class DaemonAsk(private val verb: String, private val errors: TerminalOutput) {
    fun key(daemon: LocalDaemon): String? {
        val key = daemon.key()
        if (key == null) {
            errors.line("splice: no management key to ask the daemon with; `splice status` says whether it is running")
        }
        return key
    }

    fun parsed(body: String): JsonObject? = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("cli.$verb.parse_reply", failure)
        null
    }

    /** The daemon's own sentence for a refusal, or [otherwise] when it gave none. */
    fun refusal(body: String?, otherwise: String): String = JsonScalars.str(body?.let(::parsed), "error") ?: otherwise

    fun encoded(part: String): String = URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20")
}
