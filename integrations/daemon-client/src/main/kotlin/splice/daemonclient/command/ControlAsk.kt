// What a management verb does around its call, kept once: presenting the management key, turning the answer into the
// printed line and the exit code, and spelling a name into a path.
package splice.daemonclient.command

import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.FormEncoding
import splice.core.wire.HttpStatus

/** The exit codes a control-plane verb leaves (docs/specs/peer-messaging.md 5); 0, 1 and 2 mean the same across the
 *  CLI. */
public object VerbExit {
    // why: success is 0 for every splice verb, so a script can test `splice peer send` like any command.
    public const val DONE: Int = 0

    // why: 1 is the CLI's refusal: the daemon said no, or the key file could not be read.
    public const val REFUSED: Int = 1

    // why: 2 is the CLI's usage error, as every other splice verb answers a bad argv.
    public const val BAD_USAGE: Int = 2

    // why: spec 5, 3 is an unreachable daemon: none answered, or it stopped mid-call, and then the printed line says
    // the request may have run, so a send retried after it can arrive twice.
    public const val UNREACHABLE: Int = 3

    // why: spec 5, 4 is the send rate's 429, so a caller backs off rather than giving up.
    public const val RATE_LIMITED: Int = 4

    // why: spec 5, 5 is a 502 or 503: the helper or the target's socket failed, and a later try may pass.
    public const val TRANSPORT: Int = 5

    /** The exit code of a call the daemon refused with [status]. */
    public fun refused(status: Int): Int =
        when (status) {
            HttpStatus.TOO_MANY_REQUESTS -> RATE_LIMITED
            HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE -> TRANSPORT
            else -> REFUSED
        }
}

/** The line a successful call prints, from the daemon's answer. */
public fun interface ControlLine {
    public operator fun invoke(reply: JsonObject): String?
}

/** How a verb asks the daemon and prints what it answers. */
public class ControlAsk(private val call: ControlCall, private val out: TerminalOutput) {
    /** Makes [asked] with the management key and prints its answer as [finish] does. With no key to present, the
     *  reason is already printed and the exit code is the CLI's refusal. */
    public fun managed(asked: ControlRequest, json: Boolean = false, line: ControlLine): Int {
        val key = call.managementKey() ?: return VerbExit.REFUSED
        return finish(call.call(asked, key), json, line)
    }

    /** Prints a 2xx and answers 0: [line]'s text, or for [json] the daemon's whole answer on one line. Anything else
     *  is the exit code the call already chose, its reason already printed. */
    public fun finish(answer: ControlAnswer, json: Boolean = false, line: ControlLine): Int = when (answer) {
        is ControlAnswer.Exit -> answer.code
        is ControlAnswer.Ok -> {
            val text = if (json) answer.body.toString() else line(answer.body)
            text?.let { out.line(it) }
            VerbExit.DONE
        }
    }

    /** [name] as it goes into a path or a query: an email's `@` and `+`, and a space, arrive as they were typed. */
    public fun segment(name: String): String = FormEncoding.percentEncode(name)
}
