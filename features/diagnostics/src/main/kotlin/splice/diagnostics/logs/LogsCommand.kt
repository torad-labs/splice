// NEW: (JW-08, no Node source) `splice logs [--provider <key>] [--tail N] [--follow]`. Every
// remediation path ends at daemon.log, but until now there was no CLI verb to reach it and the
// dashboard panel — the only surface — needs the daemon up, a browser, and the mgmt-key, exactly
// what is broken when you need logs. This reuses LogFileSource (a pure byte-bounded Files read +
// tag filter), so it works with the daemon STOPPED: no HTTP, no key. 0.7.0: the filter is a provider's key, the tag
// every line of its gateway turns carries; there are no heads to name.
package splice.diagnostics.logs

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.topology.TopologyStatePaths
import java.nio.file.Files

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
        followTail(logFile, source, followStart(source, opts.tail))
        return true
    }

    /** DR-135 (review 2026-08-31): the --follow START, which is the shape the row names and the
     *  first fix missed — it repaired only followPoll's discontinuity branch. `logs()` printed
     *  `tail()` and then followTail independently stat'd Files.size for its baseline, the same
     *  stat-versus-read split one level up: tail withholds a torn final line, the stat counts it,
     *  so the poll loop began PAST bytes nobody had seen. Measured on codex's repro, file
     *  "shown\ntorn-head": tail prints "shown", the stat baseline is 15, the end of the last
     *  printed line is 6 — nine unprinted bytes skipped, so the completed line later surfaced as a
     *  bare "-done". Initial text and initial baseline now come from ONE read, exactly as the
     *  discontinuity path does. `internal` so the start sequence is testable without the loop. */
    internal fun followStart(source: LogFileSource, tail: Int): Long {
        val head = source.tailAt(tail)
        if (head.text.isNotEmpty()) output.line(head.text)
        return head.offset
    }

    /** --follow: poll file size; reopen on shrink so a rotation (daemon.log -> daemon.log.1) does
     *  not silently freeze the tail (Main.kt's one-generation roll). Head filtering rides through
     *  LogFileSource on every poll, so a followed per-provider view stays filtered across a roll. */
    private fun followTail(logFile: java.nio.file.Path, source: LogFileSource, startOffset: Long) {
        var lastSize = startOffset
        // DR-68: a follow that cannot STAT the file must say so once per episode instead of
        // freezing silently; genuine absence (rotation gap) stays the quiet 0.
        val statWarned = java.util.concurrent.atomic.AtomicBoolean(false)
        while (true) {
            Thread.sleep(FOLLOW_POLL_MS)
            lastSize = followPoll(logFile, source, lastSize, statWarned)
        }
    }

    /** One --follow poll: print what changed since [lastSize], return the new baseline.
     *  `internal` so the poll step is testable without the infinite loop around it. */
    internal fun followPoll(
        logFile: java.nio.file.Path,
        source: LogFileSource,
        lastSize: Long,
        statWarned: java.util.concurrent.atomic.AtomicBoolean,
    ): Long {
        val size = polledSize(logFile, statWarned)
        if (size == lastSize) return lastSize
        // A shrink is a roll (daemon.log -> .1: new generation, old offsets meaningless) and a
        // zero baseline is a fresh or unreadable-recovered start — both re-baseline with the
        // bounded tail, the only safe reset across a discontinuity.
        val discontinuity = size < lastSize || lastSize == 0L
        if (discontinuity) {
            // DR-135: the new baseline is the end of the last line actually PRINTED, read
            // atomically with the text — never the `size` stat above. That stat is taken before
            // the read and counts bytes the tail withholds, so it broke DR-100's contract both
            // ways: readTail drops a torn final line, and returning `size` advanced the baseline
            // past it, so the operator saw a bare `tial` next poll and never the line's head; and
            // a line appended between the stat and the read was printed here and printed AGAIN by
            // the next delta. Every --follow start against a torn tail hit this, not just a roll —
            // persistentLogger writes through an 8 KB BufferedWriter, so any longer line reaches
            // disk in several write(2) calls.
            val fresh = source.tailAt(FOLLOW_TAIL)
            if (fresh.text.isNotEmpty()) output.line(fresh.text)
            return fresh.offset
        }
        // DR-100: ordinary growth prints exactly the NEW bytes' complete lines. The old 20-line
        // snapshot repeated up to 19 already-shown lines per new line and silently dropped any
        // burst over 20 lines inside one poll — exactly the error-storm lines being watched.
        val delta = source.readFrom(lastSize)
        if (delta.text.isNotEmpty()) output.line(delta.text)
        return lastSize + delta.consumed
    }

    /** One poll's size, with DR-68's once-per-episode unreadable warning (the DR-63 latch idiom:
     *  ANY healthy stat re-arms — a zero-byte file is a healthy read, not a continuing episode
     *  (DR-68 redo; `size > 0` was the DR-63 isNotEmpty scar reintroduced). Proven absence
     *  re-arms too (the RateLimitFile sibling); only indeterminate access holds the latch. */
    internal fun polledSize(logFile: java.nio.file.Path, warned: java.util.concurrent.atomic.AtomicBoolean): Long =
        Cancellables.runCatchingCancellable { Files.size(logFile) }
            .onSuccess { warned.set(false) }
            .getOrElse { failure ->
                val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                    !Files.exists(logFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                if (genuinelyAbsent) {
                    warned.set(false)
                } else if (warned.compareAndSet(false, true)) {
                    output.line("splice: $logFile unreadable (${SafeFailureText.render(failure)}), still polling")
                }
                0L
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
private const val FOLLOW_TAIL = 20
private const val FOLLOW_POLL_MS = 500L
