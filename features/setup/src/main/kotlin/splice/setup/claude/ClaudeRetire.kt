// NEW: head-catalog (gw-retire). `splice claude retire` and `splice claude restore`: custom heads are deprecated, and a
// person retires them now with one command, per head or all at once, and brings any back exactly as it was with the
// other. The daemon holds the heads, their live sessions and the lane, so both verbs ask it (HeadRetirement) and say
// what it answered, a line per thing done, refused or left; the exit status is 1 when any head named stayed as it was.
//
//   splice claude retire <command|key>... | --all   [--anyway]
//   splice claude restore <command|key>... | --all  [--anyway]
//
// `--anyway` goes ahead where the answer without it named what stands in the way: a live session, or changed files.
package splice.setup.claude

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars
import splice.setup.desktop.DoorClient
import splice.setup.desktop.UNREADABLE

internal class ClaudeRetire(private val client: DoorClient, private val out: TerminalOutput) {
    /** [verb], `retire` or `restore`, on the heads [args] name, or on every one with `--all`. */
    fun run(verb: String, args: List<String>): Int {
        val rest = args - ANYWAY
        val all = rest == listOf(RETIRE_ALL)
        val named = rest.isNotEmpty() && rest.none { it.startsWith("-") }
        if (all || named) return asked(verb, rest, all, ANYWAY in args)
        return client.refused("usage: splice claude $verb (<command|key>... | $RETIRE_ALL) [$ANYWAY]")
    }

    private fun asked(verb: String, rest: List<String>, all: Boolean, anyway: Boolean): Int {
        val body = buildJsonObject {
            if (all) put("all", true) else putJsonArray("heads") { rest.forEach { add(JsonPrimitive(it)) } }
            if (anyway) put("anyway", true)
        }
        val reply = client.posted(verb, body.toString()) ?: return 1
        val answer = client.parsed(reply) ?: return client.refused(UNREADABLE)
        (answer["said"] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str).forEach { out.line("splice: $it") }
        return if (JsonScalars.str(answer, "ok") == "true") 0 else 1
    }
}

private const val RETIRE_ALL = "--all"
private const val ANYWAY = "--anyway"
