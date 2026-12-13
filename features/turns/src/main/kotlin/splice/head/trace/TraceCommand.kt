// NEW: V4-174 — `splice trace <head|provider> [--last N] [--session S] [--turn ID] [--json] [--purge]`: the
// operator's read of a head's full request/response trace, from the day files and with no daemon
// (the perf/logs idiom). The head is checked against the topology first so a typo names the heads
// that exist instead of printing an empty trace. Nov 29, 2026: a provider the gateway serves with no head is
// read too, by the name its door turns are traced under, so a door-only install's turns are not refused. A turns slice beside the TraceStore that writes
// these files (LAYOUT-01): app supplies the topology read and the two terminal streams.
package splice.head.trace

import splice.core.memory.HeapBudget
import splice.core.memory.HeapCapacityException
import splice.core.storage.DayPurge
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.upstream.memory.JvmHeap
import java.nio.file.Path

internal const val TRACE_USAGE =
    "usage: splice trace <head|provider> [--last N] [--session S] [--turn ID] [--json] [--purge]"

// why: a screenful of turns when no --last is given; the whole day is a jq job, not a table. The
// console's list takes the same default (TraceRoute).
internal const val DEFAULT_LAST = 20

internal data class TraceOpts(
    val head: String,
    val last: Int = DEFAULT_LAST,
    val session: String? = null,
    val turn: String? = null,
    val json: Boolean = false,
    val purge: Boolean = false,
)

/** `splice trace`. [output] is stdout, [errors] stderr: `--json | jq` must never read a refusal. */
public class TraceCommand(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    private val heads: TraceHeadSource,
    private val traceDirs: TraceDirSource,
    heap: HeapBudget = JvmHeap.budget,
) {
    private val rows = TraceRows(heap = heap)
    private val view = TraceView(output)

    private data class ResolvedTrace(val fileKey: String, val knob: String)

    public fun trace(args: List<String>, envReader: EnvReader): Boolean {
        val opts = parseTraceArgs(args)
            ?: return fail("unknown or malformed arguments ${args.joinToString(" ")}\n$TRACE_USAGE")
        val resolved = resolve(opts.head, envReader) ?: return false
        val traceDir = traceDirs.traceDir(envReader)
        val targeted = opts.copy(head = resolved.fileKey)
        return if (targeted.purge) purge(targeted.head, traceDir) else show(targeted, traceDir, resolved.knob)
    }

    /** V4-338: only the table says how many turns are on disk, so only the table reads every line; --json
     *  and --turn stop once they hold their turns. Either way one line is held at a time. */
    private fun show(opts: TraceOpts, traceDir: Path, knob: String): Boolean {
        if (rows.days(traceDir, opts.head).deleted()) {
            return if (opts.turn == null) {
                view.printDeleted(opts.head, opts.json)
            } else {
                fail("$TRACE_DELETED_REASON for ${opts.head}; no turn ${opts.turn}")
            }
        }
        val ask = TraceAsk(opts.last, opts.session, opts.turn)
        val whole = opts.json || opts.turn != null
        return if (whole) records(opts, traceDir, ask) else table(opts.head, traceDir, ask, knob)
    }

    private fun table(head: String, traceDir: Path, ask: TraceAsk, knob: String): Boolean {
        val read = Cancellables.runCatchingCancellable { rows.summaries(traceDir, head, ask) }
            .getOrElse { return unreadable(head, traceDir, it) }
        return view.printTable(head, traceDir, read, knob)
    }

    private fun records(opts: TraceOpts, traceDir: Path, ask: TraceAsk): Boolean {
        val turns = Cancellables.runCatchingCancellable { rows.turns(traceDir, opts.head, ask) }
            .getOrElse { return unreadable(opts.head, traceDir, it) }
        return when {
            opts.turn != null && turns.isEmpty() -> fail("no turn ${opts.turn} in ${opts.head}'s trace")
            opts.json -> view.printJson(turns)
            else -> view.printTurn(opts.head, turns.single())
        }
    }

    /** V4-286: a trace dir or day that cannot be read is said, never an empty table blaming the knob. More turns than
     *  the command's memory holds is said as that, with what to ask for instead: every turn asked for is held whole
     *  before any is printed, and a turn carries its whole conversation. */
    private fun unreadable(head: String, traceDir: Path, failure: Throwable): Boolean =
        if (failure is HeapCapacityException) {
            fail(
                "the turns asked for do not fit in this command's memory; " +
                    "ask for fewer with --last N, or for one with --turn ID",
            )
        } else {
            fail("cannot read $head's trace under $traceDir: ${SafeFailureText.render(failure)}")
        }

    /** Deletes the head's day files and says what went and what stayed; nothing else in the directory
     *  is touched. A file that stayed, or a directory that could not be listed, fails the command. */
    private fun purge(head: String, traceDir: Path): Boolean =
        when (val purge = rows.days(traceDir, head).purge()) {
            is DayPurge.Unlisted ->
                fail("cannot list $traceDir: ${SafeFailureText.render(purge.failure)}; nothing was purged")
            is DayPurge.Listed -> {
                if (purge.deleted.isEmpty() && purge.failed.isEmpty()) {
                    output.line("splice trace: nothing to purge; no trace files for $head under $traceDir")
                }
                if (purge.deleted.isNotEmpty()) {
                    output.line("splice trace: purged ${purge.deleted.size} day file(s) of $head:")
                    purge.deleted.forEach { output.line("  $it") }
                }
                purge.failed.forEach { (file, failure) ->
                    errors.line("splice trace: could not delete $file: ${SafeFailureText.render(failure)}")
                }
                purge.failed.isEmpty()
            }
        }

    /** The table [head]'s trace switch is set in: a head's, or a provider's the gateway serves with no head (a
     *  door-only install's). Null once a name that is neither is refused with the heads and providers that exist. */
    private fun resolve(head: String, envReader: EnvReader): ResolvedTrace? =
        when (val configured = heads.load(envReader)) {
            is TraceHeads.Unreadable ->
                null.also { fail("cannot read ${configured.path}: ${SafeFailureText.render(configured.failure)}") }
            is TraceHeads.Configured -> {
                val provider = configured.providers[head]
                val fileKey = configured.traceKeys[head] ?: head
                when {
                    head in configured.names -> ResolvedTrace(fileKey, "[heads.$head.overrides]")
                    provider != null -> ResolvedTrace(fileKey, "[providers.$provider.overrides]")
                    else -> null.also { refuseName(head, configured) }
                }
            }
        }

    /** A file with no head (0.7.0's providers-only file) is refused in a provider's words alone: such a person has no
     *  head to name, so the list of none is left out. */
    private fun refuseName(head: String, configured: TraceHeads.Configured) {
        val providers = configured.providers.keys.sorted().joinToString(", ").ifEmpty { "none" }
        if (configured.names.isEmpty()) {
            fail("no provider named '$head' in ${configured.path}; providers: $providers")
            return
        }
        val heads = configured.names.sorted().joinToString(", ")
        fail("no head or provider named '$head' in ${configured.path}; heads: $heads; providers: $providers")
    }

    private fun fail(message: String): Boolean {
        errors.line("splice trace: $message")
        return false
    }

    internal fun parseTraceArgs(args: List<String>): TraceOpts? {
        var opts = TraceOpts(head = "")
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            val takesValue = arg in VALUE_FLAGS
            opts = applyArg(opts, arg, if (takesValue) args.getOrNull(i + 1) else null) ?: return null
            i += if (takesValue) 2 else 1
        }
        return opts.takeIf { it.head.isNotEmpty() }
    }

    /** One argument folded into the options; null refuses it (a missing value, a second head, an
     *  unknown flag, a count that is not positive). */
    private fun applyArg(opts: TraceOpts, arg: String, value: String?): TraceOpts? = when (arg) {
        "--json" -> opts.copy(json = true)
        "--purge" -> opts.copy(purge = true)
        in VALUE_FLAGS -> value?.let { applyValue(opts, arg, it) }
        else -> if (opts.head.isEmpty() && !arg.startsWith("-")) opts.copy(head = arg) else null
    }

    /** A session or turn value is an id: a blank one, or a flag (`--turn --help`), is refused rather
     *  than filtered on, so a flag is never read as the id it was meant to follow. */
    private fun applyValue(opts: TraceOpts, flag: String, value: String): TraceOpts? = when (flag) {
        "--last" -> value.toIntOrNull()?.takeIf { it > 0 }?.let { opts.copy(last = it) }
        "--session" -> opts.copy(session = value).takeIf { isId(value) }
        else -> opts.copy(turn = value).takeIf { isId(value) }
    }

    private fun isId(value: String): Boolean = value.isNotBlank() && !value.startsWith("--")
}

private val VALUE_FLAGS = setOf("--last", "--session", "--turn")
