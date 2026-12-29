// NEW: (JW-08, no Node source) `splice logs [--provider <key>] [--tail N] [--follow]`. Every
// remediation path ends at daemon.log, but until now there was no CLI verb to reach it and the
// dashboard panel — the only surface — needs the daemon up, a browser, and the mgmt-key, exactly
// what is broken when you need logs. This reuses LogFileSource (a pure byte-bounded Files read +
// tag filter), so it works with the daemon STOPPED: no HTTP, no key. 0.7.0: the filter is a provider's key, the tag
// every line of its gateway turns carries; there are no heads to name.
package splice.diagnostics.logs

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.topology.TopologyStatePaths

/** The `logs` verb as a cohesive unit of behavior (Kotlin style law, 2026-08-15: main sources
 *  carry no top-level functions). Every member keeps the old function's name. */
public class LogsCommand(private val output: TerminalOutput, private val errors: TerminalOutput) {

    public fun logs(args: List<String>, envReader: EnvReader): Boolean {
        val opts = parseLogsArgs(args) ?: return false
        val statePaths = TopologyStatePaths(envReader).current()
        val logFile = statePaths.logsDir.resolve("daemon.log")
        val source = LogFileSource(logFile, opts.provider?.let { "[$it]" })

        // Missing file is not an error (a fresh install has no turns yet) — empty output, exit 0.
        if (!opts.follow) {
            val head = source.tail(opts.tail)
            if (head.isNotEmpty()) output.line(head)
            return true
        }
        val follow = LogFollow(logFile, source, output)
        follow.start(opts.tail)
        while (true) {
            Thread.sleep(FOLLOW_POLL_MS)
            follow.poll()
        }
    }

    private fun parseLogsArgs(args: List<String>): LogsOpts? {
        val opts = LogsOpts()
        val flags = args.filter { it == "--follow" || it == "-f" }
        opts.follow = flags.isNotEmpty()
        val valued = args.filterNot { it == "--follow" || it == "-f" }
        val error = applyValuedLogsArgs(valued, opts)
        if (error != null) {
            errors.line("splice logs: $error\nusage: splice logs [--provider <key>] [--tail N] [--follow|-f]")
            return null
        }
        return opts
    }

    /** Consumes the value-taking options (--provider/--tail) as (flag, value) pairs; returns an error
     *  string or null. Flags were stripped by the caller, so every entry here must pair. */
    private fun applyValuedLogsArgs(valued: List<String>, opts: LogsOpts): String? {
        var i = 0
        var error: String? = null
        while (i < valued.size && error == null) {
            val flag = valued[i]
            val value = valued.getOrNull(i + 1)
            error = when {
                // V4-309: a flag is never a value — `--head --help` once read the log of a head named "--help".
                value == null || value.startsWith("-") -> "$flag needs a value"
                flag == "--provider" -> {
                    opts.provider = value
                    null
                }
                flag == "--tail" -> applyTail(value, opts)
                else -> "unknown option '$flag'"
            }
            i += 2
        }
        return error
    }

    private fun applyTail(value: String, opts: LogsOpts): String? {
        val n = value.toIntOrNull()?.takeIf { it > 0 } ?: return "--tail needs a positive integer"
        opts.tail = n
        return null
    }
}

private data class LogsOpts(
    var provider: String? = null,
    var tail: Int = DEFAULT_TAIL,
    var follow: Boolean = false,
)

private const val DEFAULT_TAIL = 50
private const val FOLLOW_POLL_MS = 500L
