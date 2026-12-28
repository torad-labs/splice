// NEW: Oct 19, 2026, moved verbatim out of PeerCommand.kt by concern (ConcentrationLawTest): how `splice peer` reads
// its argv, and the seams its verbs take.
package splice.sessions.command.peer

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

public const val PEER_USAGE: String =
    "register <name> [--cwd DIR] [--send-to A,B] [--owner PID] [--display-name NAME] [--seat SEAT] | " +
        "attach [<name>] [--name NAME] [--cwd DIR] [--send-to A,B] [--owner PID] [--harness NAME] " +
        "[--env] [--json] [--hook] | " +
        "list [--machine M] [--json] | prune [--stale-days N] [--purge] [--dry-run] [--json] | " +
        "revoke <name> [--purge] | " +
        "rotate <name> | " +
        "webhook set <name> <url> [--bearer-file F] | webhook clear <name> | webhook test <name> | " +
        "limit <name> <per-minute> <burst> | limit <name> --default | " +
        "send [--as <name>] [--id ID] [--pid P [--proc-start S]] [--json] <to|peer@machine> <text|-> | " +
        "update [--as <name>] [--json] <to> <task> <revision> <text|-> | " +
        "updates [--as <name>] [--json] [task] | " +
        "inbox [--as <name>] [--after N] [--limit N] [--ack] [--json] [--follow] | " +
        "status [--as <name>] <msgId> [--json] | " +
        "codex attach [<thread>] [--cwd DIR] [--codex-home DIR] [--peer-name NAME] [--json] [--hook] | " +
        "codex detach [<thread>] [--purge] [--hook]"

internal const val HOOK_FLAG = "--hook"

/** Where `send ... -` reads its text: standard input, whole. */
internal fun interface PeerStdin {
    fun read(): String
}

/** Oct 27, 2026: `send`'s flags. `--id` names the message's msg_id, which makes a repeat answer the first send; `--pid`
 *  (a whole number) and `--proc-start` (only with it) pin the send to the process its target was resolved to. */
internal object PeerSendFlags {
    val VALUED: Set<String> = setOf("--as", "--id", "--pid", "--proc-start")

    fun valid(values: Map<String, String>): Boolean {
        val pid = values["--pid"]
        return if (pid == null) "--proc-start" !in values else pid.toLongOrNull() != null
    }

    fun body(to: String, text: String, values: Map<String, String>): JsonObject = buildJsonObject {
        put("to", to)
        put("text", JsonPrimitive(text))
        values["--id"]?.let { put("id", it) }
        values["--pid"]?.toLongOrNull()?.let { put("pid", it) }
        values["--proc-start"]?.let { put("procStart", it) }
    }
}
