// PORT-OF: splice/app/Daemon.kt (DaemonBoundary) @ ed5c868 — invariants unchanged: best-effort
// isolation at daemon/head boundaries. A cross-cutting boundary used by call sites across the
// daemon, head boot, control bind and Main's stop timeout, so it stays at root package: Main.kt
// and DaemonTest already reference it unqualified and need no edit for this move.
package splice.app

import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.app.sources.RunningBuild
import splice.client.resume.MovingTrust
import splice.codemode.WorkerArtifacts
import splice.core.config.StatePaths
import splice.core.topology.TopologyBackupName
import splice.core.util.AsyncFileIo
import splice.core.util.Cancellables
import splice.core.util.DirectoryListing
import splice.core.util.DropSink
import splice.core.util.FileTightening
import splice.core.util.FilesListing
import splice.core.util.HandledFailures
import splice.core.util.JsonlSink
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import splice.core.util.TopologyRefusal
import splice.core.util.TopologyTypeFailure
import splice.oauth.OAuthAccountRefused
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CancellationException

/** daemon.log and its one roll-over. Only the file lane's worker thread calls [append], so [writer] and [written]
 *  need no lock. Oct 13: the file is held owner-only (0600) each time it is opened, at start and after a roll, so a
 *  log's safety no longer hangs on its folder alone; the roll keeps that mode. */
private class DaemonLogFile(private val file: Path, private val rolled: Path, private val maxBytes: Long) {
    private var writer: java.io.Writer? = null

    /** The opening of every line this writer writes: the millisecond stamp, then a tag. */
    private val recordLine = Regex("^\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}] \\[")

    // A GENERATION OF ITS OWN (pre-merge review, Oct 13). The doctor's shareable tail trusts a generation only when its
    // first line and every line of its tail open the way this writer's lines do (DoctorLogPayloads): a daemon.log an
    // older release wrote can hold a record that spans lines. So a daemon.log that does not open and end that way is
    // rolled before this writer's first line, which keeps the escaped records apart from anything that was not.
    init {
        Cancellables.runCatchingCancellable { if (mixed()) Files.move(file, rolled, REPLACE_EXISTING) }
            .onFailure { System.err.print("[daemon-log] older log not rolled (${SafeFailureText.render(it)})\n") }
    }

    private var written: Long = Cancellables
        .runCatchingCancellable { if (Files.exists(file)) Files.size(file) else 0L }
        .onFailure {
            System.err.print("[daemon-log] size probe failed (${SafeFailureText.render(it)}); starting at 0\n")
        }
        .getOrDefault(0L)

    /** Whether daemon.log holds a line this writer would not write, at its opening or in the tail the doctor reads. */
    private fun mixed(): Boolean {
        if (!Files.isRegularFile(file) || Files.size(file) == 0L) return false
        val head = Files.newInputStream(file).use { String(it.readNBytes(LOG_HEAD_BYTES), Charsets.UTF_8) }
        val tail = JsonlSink.readTail(file, LOG_TRUSTED_TAIL_BYTES)
        return !recordLine.containsMatchIn(head) || tail.any { it.isNotBlank() && !recordLine.containsMatchIn(it) }
    }

    /** True when [line] reached daemon.log; a line it refused still goes to stderr, the one lane left for it. */
    fun append(line: String, echo: Boolean): Boolean {
        if (echo) System.err.print(line)
        val outcome = Cancellables.runCatchingCancellable {
            if (written >= maxBytes) {
                writer?.close()
                Files.move(file, rolled, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                writer = null
                written = 0L
            }
            val w = writer ?: Files.newBufferedWriter(file, CREATE, APPEND).also {
                writer = it
                val _ = SecureFile.ownerOnlyFile(file)
            }
            w.write(line)
            w.flush()
            written += line.toByteArray(Charsets.UTF_8).size
        }.onFailure { failure ->
            val stderrSink = LogSink { System.err.print("$it\n") }
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable { writer?.close() },
                "daemon_log.close_failed_writer",
                stderrSink,
            )
            writer = null
            // SH-14: a failed rotate used to leave `written` >= the cap forever — every later
            // line re-entered the rotate branch, threw BEFORE reaching newBufferedWriter, and
            // daemon.log went silent permanently. Reconcile from disk so the next line
            // self-corrects, and say so on stderr (the one lane still alive here).
            // The rotate failure and the reconciled size are printed together below; this
            // stat's own failure has nowhere further to go than that same line, so it maps to 0.
            written = Cancellables.runCatchingCancellable { if (Files.exists(file)) Files.size(file) else 0L }
                .getOrElse { statFailure ->
                    HandledFailures.record("daemon_log.reconcile_size", statFailure, stderrSink)
                    0L
                }
            System.err.print(
                "[daemon-log] write/rotate failed (${SafeFailureText.render(failure)}); " +
                    "size reconciled to $written\n",
            )
            if (!echo) System.err.print(line)
        }
        return outcome.isSuccess
    }
}

/**
 * Best-effort isolation at daemon/head boundaries without turning cancellation or fatal JVM
 * failures into a merely degraded head. Expected I/O and assembly failures become [Result]
 * failures; cancellation and [Error] always escape.
 *
 * A constructed collaborator rather than a free function (Kotlin style law, 2026-08-15); every
 * user holds one. `inline` is LOAD-BEARING and must stay: six call sites pass a lambda, and the
 * non-local-return semantics plus the absent allocation are part of the boundary's contract.
 */
internal class DaemonBoundary(private val listing: DirectoryListing = FilesListing) {

    internal inline fun <T> runCatchingDaemonBoundary(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IOException) {
        Result.failure(failure)
    } catch (failure: IllegalArgumentException) {
        Result.failure(failure)
    } catch (failure: IllegalStateException) {
        Result.failure(failure)
    }

    /** #525 (Nov 13, 2026): begins, before the wait for the daemon lock, what the start needs and can make without
     *  it. A daemon the launcher starts beside a running one waits for it to hand over, 3.5 s on the machine this
     *  was measured on, while the running one serves every request. After the hand-over each command's requests
     *  wait for this start, and thread samples of one showed its first second going to three things: a hash of this
     *  jar to pin the code-mode worker's copy of it, the JVM's management server that HeapFlags asks, and
     *  kotlin-reflect's built-ins, which the first Ktor plugin a process loads reads. Samples of a later start showed
     *  a fourth: the digest of this jar's pricing classes, which every command made for itself (RunningBuild). None of
     *  them reads what the retiring daemon still writes: a pin lives in a folder of the process's own.
     *
     *  Each piece is kept by the process (the pin and the digest by a lazy, the server by the JVM, the plugin by
     *  its class), so the start takes one that is made, waits for one that is still being made, and makes one that
     *  failed here itself, where it fails with its own reason as it always did. A start with no daemon to wait
     *  for gets the lock at once and loses nothing: the pieces run beside it. */
    internal fun beginAheadOfLock(scope: CoroutineScope = LifecycleScope(ProcessDispatchers().io())) {
        ahead(scope) { WorkerArtifacts.pinAtBoot() }
        ahead(scope) { val _ = ManagementFactory.getPlatformMBeanServer() }
        ahead(scope) { val _ = HttpTimeout.key }
        ahead(scope) { val _ = RunningBuild.id() }
    }

    private inline fun ahead(scope: CoroutineScope, crossinline piece: () -> Unit) {
        val _ = scope.launch {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { piece() },
                "daemon.begin_ahead_of_lock",
            )
        }
    }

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

    /** The line [persistentLogger] says about [logsDir], or null when the dir exists and is owner-only.
     *  A dir that could not be MADE is its own sentence (v0.4.0 review round 2): it was reported as
     *  "could not be held owner-only … other local users can read", an exposure that does not exist,
     *  while the one that does went unsaid — no daemon.log is kept, so the lines reach stderr only. */
    internal fun logsDirProblem(logsDir: Path): String? =
        Cancellables.runCatchingCancellable { SecureFile.ownerOnlyDirectory(logsDir) }.fold(
            onSuccess = { why -> why?.let { ownerOnlyRefusal(logsDir, it) } },
            onFailure = { failure ->
                "[daemon-log] $logsDir could not be created (${SafeFailureText.render(failure)}): " +
                    "no daemon.log is kept; log lines reach stderr only"
            },
        )

    /** v0.4.0: what splice owns of its state ([StatePaths.ownedDirs]) held owner-only BEFORE the first
     *  write into it (the lock), and re-asserted on every start: a root an older splice or the umask
     *  left 775 exposed every store in it to other local users. Returns one log line per directory
     *  still open; the caller writes them once its logger exists, which is after the lock. */
    internal fun secureStateDirs(statePaths: StatePaths): List<String> =
        statePaths.ownedDirs.mapNotNull { dir -> SecureFile.ownerOnlyDirectory(dir)?.let { ownerOnlyRefusal(dir, it) } }

    /** Oct 11, 2026: no move is in flight across a start. A move in flight says which folder its launch may carry
     *  the operator's trust for (MovingTrust); a daemon that died between the press and the launch would leave that
     *  standing, and the grant would outlive the move it was for. Returns one line when it cleared any, else none.
     *  Called by the start once it holds the lock: the records are the running daemon's until then. */
    internal fun clearMovesInFlight(statePaths: StatePaths): List<String> =
        Cancellables.runCatchingCancellable { MovingTrust(statePaths.movingTrustDir).sweep() }
            .fold(
                onSuccess = { cleared ->
                    if (cleared == 0) emptyList() else listOf("cleared $cleared move(s) an older start left")
                },
                // a record that cannot be cleared never stops the start: it is said, and the launch that reads it
                // trusts home for one launch of one session that is no longer moving
                onFailure = { listOf("a move left in flight could not be cleared: " + SafeFailureText.render(it)) },
            )

    /** V4-278: splice.toml and every backup of it held owner-only on every start, beside
     *  [secureStateDirs]. V4-275 writes them 0600, but an older splice left them at the umask, and
     *  they can hold header secrets (extra_headers). A linked config is tightened at its target. The
     *  backups here are the ones an older splice's console writer left beside the path splice reads,
     *  and only names in its shape (V4-284: a copy of the operator's own is theirs, whatever its
     *  mode); the writer now keeps them in the state dir, under [secureStateDirs]. Returns one line
     *  per file whose mode changed, naming the mode it had, and one warning per file still open; a
     *  file that cannot be tightened never stops the start. */
    internal fun secureConfig(configPath: Path): List<String> {
        val listed = Cancellables.runCatchingCancellable {
            listing.list(configPath.toAbsolutePath().parent)
                .filter { TopologyBackupName.isBackupOf(configPath, it) }
                .sorted()
        }
        val backups = listed.getOrElse { failure ->
            return listOfNotNull(configLine(configPath)) +
                "[config] WARNING: the backups beside $configPath could not be listed " +
                "(${SafeFailureText.render(failure)}), so one an older splice left open stays open"
        }
        return (listOf(configPath) + backups).mapNotNull(::configLine)
    }

    private fun configLine(file: Path): String? = when (val result = SecureFile.ownerOnlyFile(file)) {
        FileTightening.Held -> null
        is FileTightening.Tightened ->
            "[config] $file was ${result.was}, open to other local users; it is ${result.now} now"
        is FileTightening.Open ->
            "[config] WARNING: $file could not be made owner-only (${result.why}), so other local users " +
                "can read the header secrets it may hold"
    }

    private fun ownerOnlyRefusal(dir: Path, why: String): String =
        "[state] $dir could not be held owner-only ($why), so other local users can read what splice keeps there"

    /** JW-01: the last-resort boot net. Writes SYNCHRONOUSLY — the async file lane is a daemon
     *  thread that dies with the JVM, and this fires when the JVM is dying. No catch clause on the
     *  boot path itself (an uncaught-exception handler needs none), so the cancellation and
     *  broad-catch walls stay untouched. Covers runtime uncaught throwables on other threads too —
     *  a net, not a boot-only special case.
     *
     *  DR-170: this rendered `e.stackTraceToString()` — the whole throwable, MESSAGE included — to
     *  stderr and appended it to daemon.log, defeating DR-65 on the one path that parses
     *  splice.toml. [Main.runDaemon] installs this handler BEFORE TopologyLoader runs, and a ktoml
     *  decoding failure is a SerializationException, which [runCatchingDaemonBoundary] does not
     *  catch, so it lands here; ktoml quotes the offending line, and DR-92 established that
     *  splice.toml legally carries credential-like values in extra_headers. Doctor (DR-92) and the
     *  CLI verbs (DR-99) already withhold on the same input. The message now goes through the
     *  sanctioned renderer this file already used ten lines above.
     *
     *  The FRAMES are kept deliberately rather than dropped with the message. Withholding both
     *  would leave an operator whose daemon will not start with a single sentence that names
     *  nothing, which is precisely the /dev/null outcome JW-01 exists to end — and a frame is a
     *  class, a method and a line number produced by the VM, never a byte of the file that failed
     *  to parse. Message and frames are separable here, so the law costs no diagnosis.
     *
     *  V4-366: a [TopologyTypeFailure] is the exception to the frames. It is the operator's own
     *  splice.toml line, already reduced to a key, a line number and an expected type by the loader, so
     *  the frames would only bury it (seven of them under one sentence, and no fix). It prints as that
     *  sentence and what to write instead, on one line; no value can be in it because the class holds
     *  A [TopologyRefusal] is the same exception for a whole file: every finding of splice.toml as a key path, a
     *  line and a reason, listed once and never with a value.
     *  none. Handled here rather than caught at the parse: the boot path keeps no catch clause. */
    internal fun bootFailureHandler(statePaths: StatePaths): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, e ->
            val stamp = "[${logStamp.format(LocalDateTime.now())}] [daemon] "
            val line = when (e) {
                is TopologyTypeFailure -> "$stamp${SafeFailureText.render(e)}. Fix: ${e.fix()}\n"
                is TopologyRefusal -> "$stamp${SafeFailureText.render(e)}\n"
                else -> "${stamp}UNCAUGHT on ${thread.name}: ${SafeFailureText.render(e)}\n" + bootFrames(e)
            }
            System.err.print(line)
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable {
                    // The crash line is this handler's one job; a logs dir left open was already said at
                    // boot, by persistentLogger's logsDirProblem.
                    val _ = SecureFile.ownerOnlyDirectory(statePaths.logsDir)
                    Files.writeString(statePaths.logsDir.resolve("daemon.log"), line, CREATE, APPEND)
                    val _ = SecureFile.ownerOnlyFile(statePaths.logsDir.resolve("daemon.log"))
                },
                "daemon.boot_failure_log",
                LogSink { System.err.print("$it\n") },
            )
        }

    /** DR-170: the boot trace WITHOUT its message. A StackTraceElement is a declaring class, a
     *  method, a file and a line — all produced by the VM from the loaded class, none of them
     *  content of the file whose parse failed — so the frames carry the whole diagnostic value of
     *  a stack trace and none of its DR-65 hazard. Bounded because an uncaught boot failure can
     *  carry a deep or recursive trace, and this writes synchronously into a rotating log. */
    private fun bootFrames(failure: Throwable): String = buildString {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque<Pair<String, Throwable>>()
        pending.addLast("failure" to failure)
        while (pending.isNotEmpty() && seen.size < BOOT_TRACE_FAILURES) {
            val (relation, current) = pending.removeFirst()
            if (!seen.add(current)) continue
            append("$relation: ${SafeFailureText.render(current)}\n")
            current.stackTrace.take(BOOT_TRACE_FRAMES).forEach { frame -> append("    at $frame\n") }
            current.cause?.let { pending.addLast("caused by" to it) }
            current.suppressed.take(BOOT_TRACE_FAILURES).forEach { pending.addLast("suppressed" to it) }
        }
    }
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

// One rolled generation at 64MB caps daemon.log disk at ~128MB — plenty of tail history, bounded.
private const val MAX_LOG_BYTES = 64L * 1024 * 1024

// why: a line's stamp and tag fit in 64 bytes, all the opening check reads.
private const val LOG_HEAD_BYTES = 64

// why: the doctor's log tail reads the last MiB of each generation (DoctorReportTail's LOG_TAIL_BYTES), so the writer
// checks the same window it will be judged by.
private const val LOG_TRUSTED_TAIL_BYTES = 1 shl 20

// DR-170: deep enough to name the failing call chain through the daemon's own boot, short enough
// that a recursive trace cannot flood a synchronous write into the log.
private const val BOOT_TRACE_FRAMES = 20

// Eight links cover nested coroutine/transport wrappers while capping a synchronous crash write at 160 frames.
private const val BOOT_TRACE_FAILURES = 8
