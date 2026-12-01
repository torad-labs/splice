// NEW: v0.4.0 FEATURES.md §5 — the running daemon's side of an upgrade — wait until every head's
// inflight on /api/heads is zero (or --now), restart the user unit when one supervises the daemon
// (any splice.service the host installed) and the plain restart verb otherwise, then CONFIRM: the daemon that
// answers /health must report the version that was just activated. Neither path's exit code is that
// proof — the restart verb polled for the OLD CLI's own version and called a good restart a failure,
// and a unit whose file names the jar but whose daemon was started by hand restarted a JVM that lost
// the daemon lock and exited 0 while the squatter kept serving the old jar (review 2026-09-14).
// Oct 13 (pre-merge review): the version alone is not the proof either. A daemon on the new jar whose heads failed to
// boot answers /health with that version, so the verdict waits for /health's readiness verdict as well.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import splice.lifecycle.upgrade.aftercare.AFTERCARE_AUTO_FLAG
import splice.lifecycle.upgrade.aftercare.AFTERCARE_FLAG
import java.nio.file.Path

private const val MAX_WAIT_MS = 30L * 60 * 1000
private const val NANOS_PER_MS = 1_000_000L

// why: a restarted daemon answers /health before its heads finish booting, and a head's boot discovers its models over
// the network, so the wait for a ready daemon is a minute (240 looks of 250 ms), not the few seconds a version takes.
private const val CONFIRM_POLLS = 240

private const val CONFIRM_POLL_MS = 250L

/** How long the upgrade waits and how often it looks: for in-flight turns to drain, and for the restarted daemon to
 *  answer. One policy, because a rig that wants speed wants all three fast. */
internal class UpgradePacing(
    val pollMs: Long = INFLIGHT_POLL_MS,
    private val maxWaitMs: Long = MAX_WAIT_MS,
    private val confirmPollMs: Long = CONFIRM_POLL_MS,
) {
    /** True once the idle wait that began at [startNanos] has used up its allowance. */
    fun idleWaitSpent(startNanos: Long): Boolean = (System.nanoTime() - startNanos) / NANOS_PER_MS >= maxWaitMs

    /** The pause between two looks at the in-flight turns. */
    fun pause() = Thread.sleep(pollMs)

    /** The pause between two looks at the restarted daemon. */
    fun confirmPause() = Thread.sleep(confirmPollMs)
}

/** Restarts the daemon the plain way (`splice restart`: stop, then cold start from this shell),
 *  waiting for a daemon that reports [expectedVersion]. The restart verb is app's; it arrives here. */
public fun interface VersionedRestart {
    public operator fun invoke(expectedVersion: String): Boolean
}

/** What /health reports right now: the daemon's version and whether its heads are ready (/health's `ok`). */
internal data class DaemonHealth(val version: String?, val ready: Boolean)

/** Reads /health now, or null when nothing answers. */
internal fun interface DaemonHealthRead {
    operator fun invoke(): DaemonHealth?
}

/** The outcome of a restart, decided by what answers /health afterwards. */
internal sealed class DaemonRestarted {
    /** The daemon serves the activated version, and /health says its heads are ready. */
    object Serving : DaemonRestarted()

    /** The activated version answers, but /health never said its heads were ready. */
    object NotReady : DaemonRestarted()

    /** A daemon answers, but with another version: the restart did not reach the one serving. */
    data class StillOld(val version: String) : DaemonRestarted()

    /** Nothing answers /health after the restart. */
    object NotAnswering : DaemonRestarted()
}

internal class UpgradeDaemon(
    private val output: TerminalOutput,
    private val process: UpgradeProcess,
    private val inflight: UpgradeInflight,
    private val restartVerb: VersionedRestart,
    private val health: DaemonHealthRead,
    private val pacing: UpgradePacing = UpgradePacing(),
    /** V4-176: the unit that supervises this install, by name, from the knob layer. splice does not
     *  own it and cannot assume one is there — an absent or inactive unit is the "started by hand"
     *  arm below, which the restart verb handles. Hardcoding the name made a box whose packager
     *  called the unit something else look permanently unsupervised. */
    userUnit: String,
) {
    private val unit = UpgradeUnit(userUnit, process)

    /** True only when every head reports zero turns, or no daemon exists at all. A read that cannot
     *  see the turns (key, timeout, shape) is waited out like a busy one and then refused: an unknown
     *  count is never treated as zero. False leaves the candidate staged. */
    fun waitIdle(now: Boolean): Boolean {
        if (now) return true
        val start = System.nanoTime()
        var read = inflight()
        while (!idle(read) && !pacing.idleWaitSpent(start)) {
            output.line("  ${"waiting".padEnd(UPGRADE_PAD)} ${describe(read)}")
            pacing.pause()
            read = inflight()
        }
        if (read is InflightRead.Unknown) {
            output.line("  ${"waiting".padEnd(UPGRADE_PAD)} ${describe(read)}; not activating")
        }
        return idle(read)
    }

    private fun idle(read: InflightRead): Boolean =
        read is InflightRead.NoDaemon || (read as? InflightRead.Count)?.turns == 0

    private fun describe(read: InflightRead): String = when (read) {
        is InflightRead.Count -> "${read.turns} turn(s) in flight; restarting when they finish"
        is InflightRead.Unknown -> "in-flight count unknown (${read.reason})"
        InflightRead.NoDaemon -> "no daemon running"
    }

    /** The user unit when one supervises THIS install (UpgradeUnit), else the restart verb,
     *  whose stop is the only one that reaches a daemon started by hand. Whatever ran, the verdict is
     *  /health's: it must report [version] and say its heads are ready.
     *
     *  V4-220: the release activated AFTER [waitIdle], and a compaction that started meanwhile is the one
     *  turn a restart must not cut, so either path first takes the wait the console's restart and `splice
     *  restart` take (CompactionWait). [now] skips it, as `--now` skips [waitIdle]. */
    fun restart(liveJar: Path, version: String, now: Boolean, waitAll: Boolean = false): DaemonRestarted {
        val supervises = unit.supervises(liveJar)
        if (!now) {
            val mode = when {
                waitAll -> CompactionWaitMode.ALL_REQUESTED
                supervises -> CompactionWaitMode.STOPS_WHOLE_ONLY
                else -> CompactionWaitMode.ALL_NO_UNIT
            }
            CompactionWait(output, inflight, pacing.pollMs).await(mode)
        }
        if (supervises) {
            unit.restart()
        } else {
            restartVerb(version)
        }
        return confirm(version)
    }

    private fun confirm(version: String): DaemonRestarted {
        var seen: DaemonHealth? = null
        repeat(CONFIRM_POLLS) {
            seen = health()
            if (seen?.let { it.version == version && it.ready } == true) return DaemonRestarted.Serving
            pacing.confirmPause()
        }
        val last = seen?.version
        return when {
            last == version -> DaemonRestarted.NotReady
            last != null -> DaemonRestarted.StillOld(last)
            else -> DaemonRestarted.NotAnswering
        }
    }

    /** The release's own doctor, on the live jar: true only when it finds nothing red. */
    fun doctor(java: String, jar: Path): Boolean =
        process(listOf(java, "-jar", jar.toString(), "doctor"), true).code == 0

    /** The release's own aftercare (UpgradeAftercare), on the live jar: its lines are said when it ran; a jar that has
     *  no aftercare (an older release, after `--to` went back) answers with its usage and nothing is said. */
    fun aftercare(java: String, jar: Path, auto: Boolean, interactive: Boolean = System.console() != null) {
        val command = listOf(java, "-jar", jar.toString(), "upgrade", AFTERCARE_FLAG) +
            listOfNotNull(AFTERCARE_AUTO_FLAG.takeIf { auto })
        val inherit = !auto && interactive
        val ran = process(command, inherit)
        if (!inherit) {
            val said = ran.stdout.trimEnd('\n')
            if (ran.code == 0 && said.isNotEmpty()) said.lines().forEach(output::line)
        }
    }
}
