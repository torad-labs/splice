// PORT-OF: splice/app/Daemon.kt (DaemonBoundary) @ ed5c868 — invariants unchanged: best-effort
// isolation at daemon/head boundaries. A cross-cutting boundary used by call sites across the
// daemon, head boot, control bind and Main's stop timeout, so it stays at root package: Main.kt
// and DaemonTest already reference it unqualified and need no edit for this move.
package splice.app

import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.oauth.OAuthAccountRefused
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.storage.io.DirectoryListing
import splice.storage.io.DropSink
import splice.storage.io.FilesListing
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Best-effort isolation at daemon/head boundaries without turning cancellation or fatal JVM
 * failures into a merely degraded head. Expected I/O and assembly failures become [Result]
 * failures; cancellation and [Error] always escape.
 *
 * A constructed collaborator rather than a free function (Kotlin style law, 2026-08-15); every
 * user holds one. `inline` is LOAD-BEARING and must stay: six call sites pass a lambda, and the
 * non-local-return semantics plus the absent allocation are part of the boundary's contract.
 */
internal class DaemonBoundary(listing: DirectoryListing = FilesListing) {

    internal inline fun <T> runCatchingDaemonBoundary(block: () -> T): Result<T> =
        Cancellables.runCatchingBestEffort(block)

    /** The operator-facing reason a boundary-captured failure carries: rendered as [SafeFailureText] does, with the
     *  splice line it came from, because its message may quote the credential file it was parsing.
     *  A refused OAuth account carries a sentence the pool wrote itself, never file bytes or the label, so that
     *  sentence is the reason. */
    internal fun reason(failure: Throwable): String = when (failure) {
        is OAuthAccountRefused -> failure.reason
        else -> SafeFailureText.render(failure) + SafeFailureText.site(failure)
    }

    // Timestamps every log line and tees it to a persistent daemon.log (so failures and slow turns
    // survive restarts and are `tail -f`-able) in addition to stderr. The turn path only enqueues an
    // immutable line; the bounded process-wide file lane owns stderr/filesystem latency. The writer
    // stays OPEN for the daemon's lifetime. A failed write drops the writer so the
    // next line reopens. SIZE-ROTATION (audit 2026-07-18: daemon.log grew forever, ~1KB/turn): at
    // MAX_LOG_BYTES the file is moved to daemon.log.1 (one generation kept) and a fresh file opened.
    //
    // LINE TERMINATION IS NORMALIZED HERE, not trusted to callers (review of PR #62, 2026-07-27).
    // This sink used to `print`/`write` the message verbatim, so a trailing "\n" was part of every
    // caller's string by convention. That convention is invisible at the call site and silently
    // breaks whoever forgets: the kt-no-println conversion moved 14 sites off System.err.println —
    // which appends the newline for you — onto this sink, and their entries merged into one run-on
    // line in daemon.log. /mgmt/logs splits on "\n" (ControlServer.logsJson), so the endpoint this
    // whole change exists to feed emitted concatenated garbage. Exactly one terminator is appended
    // here, which is a no-op for the callers that already pass one and makes the class unrepeatable.
    //
    // V4-258: [echoToStderr] is false when stderr IS daemon-boot.log (the cold-start launchers say so,
    // BOOT_LOG_FLAG). The copy made the boot log a second daemon.log that only a spawn ever rolled, so
    // it grew for the daemon's whole life. A line daemon.log refused still goes to stderr: it is the
    // only lane left for that line.
    internal fun persistentLogger(
        logsDir: Path,
        maxBytes: Long = MAX_LOG_BYTES,
        echoToStderr: StderrEcho = StderrEcho { true },
    ): LogSink {
        // v0.4.0: owner-only, and re-asserted each start (SecureFile.ownerOnlyDirectory). daemon.log is held 0600 too
        // (DaemonLogFile), so neither has to stand for the other. A dir left
        // open, or never made, is said in the log itself once the sink below exists.
        val logsProblem = logsDirProblem(logsDir)
        val file = logsDir.resolve("daemon.log")
        val rolled = logsDir.resolve("daemon.log.1")
        val log = DaemonLogFile(file, rolled, maxBytes)

        // ONE RECORD IS ONE LINE (pre-merge review, Oct 13). A message's own CR and LF are written as the two characters
        // \r and \n, so no text a line carries (a malformed upstream payload, an exception's message) can start a line
        // of its own that reads as the daemon's, and the doctor's shareable tail can trust a stamped line's shape.
        fun stamped(msg: String): String {
            val body = msg.trimEnd('\n').replace("\r", "\\r").replace("\n", "\\n")
            return "[${logStamp.format(LocalDateTime.now())}] $body\n"
        }

        val sink = LogSink { msg ->
            val line = stamped(msg)
            // Decided when the line is logged, not when the lane writes it: a boot line queued before the
            // daemon came up still reaches the boot log (V4-353).
            val echo = echoToStderr()
            AsyncFileIo.submit(owner = logsDir) { log.append(line, echo) }
        }
        // A drop episode is written by the lane's own worker, straight to the file: submitting it would meet the
        // full lane that dropped the work.
        AsyncFileIo.reportDropsTo(DropSink { episode -> log.append(stamped(episode.line), echoToStderr()) })
        logsProblem?.let(sink::invoke)
        return sink
    }

    private val protection = BootProtection(listing)

    internal fun beginAheadOfLock(stateDir: Path) = BootWarmup().beginAheadOfLock(stateDir)

    internal fun logsDirProblem(logsDir: Path): String? = protection.logsDirProblem(logsDir)

    internal fun secureStateDirs(statePaths: StatePaths): List<String> = protection.secureStateDirs(statePaths)

    internal fun clearMovesInFlight(statePaths: StatePaths): List<String> = protection.clearMovesInFlight(statePaths)

    internal fun secureConfig(configPath: Path): List<String> = protection.secureConfig(configPath)

    internal fun bootFailureHandler(statePaths: StatePaths): Thread.UncaughtExceptionHandler =
        BootFailureReport().bootFailureHandler(statePaths)
}

// A log line has to date itself. daemon.log rotates by SIZE, never by day, so one file spans
// however many days 64MB buys — audit 2026-09-02 found 265,321 lines covering four of them — and a
// line read on its own (quoted in a report, matched by a grep, pasted into a session) carried a
// wall clock and nothing else. That is not a cosmetic gap: a session reading this file attributed a
// whole day of watchdog stalls to the build running that morning, when they were the PREVIOUS day's
// on code already replaced, and only a line-number bisect against detected midnight rollovers found
// it. Width is FIXED for a second reason found in the same audit: LocalTime/LocalDateTime.toString()
// drop the seconds field when it is zero, which stamped 4,339 live lines "[13:47]" and quietly broke
// every column-oriented read of the file.
//
// Milliseconds since Oct 13, 2026 (pre-merge review): a line in this shape was written by a daemon that writes one record
// per line, so the doctor's shareable tail keeps it, and every line written before, which a multiline payload could have
// forged, is masked whole there. Still fixed width.
internal val logStamp: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

/** Whether a daemon.log line is also printed to stderr, asked as each line is logged: always on a terminal or
 *  under the unit, and only while booting when stderr is daemon-boot.log (V4-258, V4-353). */
internal fun interface StderrEcho {
    operator fun invoke(): Boolean
}
