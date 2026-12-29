// NEW: the Settings Version card's "Check" (2026-10-12) — one tap learns the newest published release.
//
// THE ONLY WAY LATEST IS EVER LEARNED IS A TAP. No poll, no schedule: [check] runs when POST /api/upgrade/check calls it,
// and [snapshot] only reports what the last tap found. A tap reads the release the way `splice upgrade` does (the
// published sums, the launch shim checked against them, [UpgradeRelease.latest]) and sends no credential of splice's
// own.
//
// A FAILED READ REPLACES THE SNAPSHOT WITH "not read", never keeps an older answer: a number that was true last week and
// is shown beside today's date is a guess wearing a measurement's clothes.
//
// Concurrent callers share a read. A recent answer is reused only for the requested release channel.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.deleteRecursively

/** Shortest time between the starts of two reads. */
private const val MIN_GAP_MS = 10_000L
private const val CHECK_STAGING_PREFIX = "splice-upgrade-check-"

/** What the last tap found: [NEVER] before any tap, [READ] with the newest version, [NOT_READ] when the fetch failed. */
public enum class UpgradeReadState(public val wire: String) {
    NEVER("never_checked"),
    READ("read"),
    NOT_READ("not_read"),
}

/** [latest] and [readAtMillis] are set only for [UpgradeReadState.READ]; [reason] only for [UpgradeReadState.NOT_READ]. */
public data class UpgradeSnapshot(
    val state: UpgradeReadState,
    val latest: String?,
    val readAtMillis: Long?,
    val reason: String?,
)

public sealed class UpgradeCheckOutcome {
    public class Done(public val snapshot: UpgradeSnapshot) : UpgradeCheckOutcome()
}

/** [settings] names the channel at each read: on beta the newest release comes from the releases list the daemon's
 *  updater reads (ReleaseChannel), prereleases included, so the Check, `splice upgrade --check` and auto-update agree. */
public class UpgradeChecks(
    private val env: EnvReader,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val settings: AutoUpdateSettings = AutoUpdateSettings { null },
    private val release: UpgradeRelease = UpgradeRelease(
        TerminalOutput { },
        JdkUpgradeFetch(),
        JdkUpgradeProcess(),
        // The JVM this daemon runs on, which install.sh chose: the java on PATH may be older than 21, or none.
        ProcessHandle.current().info().command().orElse("java"),
    ),
    private val channel: ReleaseChannel = ReleaseChannel(env),
) {

    private val last = AtomicReference(UpgradeSnapshot(UpgradeReadState.NEVER, null, null, null))
    private val reading = ReentrantLock()
    private data class Recent(val completed: Long, val snapshot: UpgradeSnapshot)
    private val byChannel = mutableMapOf<Boolean, Recent>()

    /** What the last tap found; never fetches. */
    public fun snapshot(): UpgradeSnapshot = last.get()

    /** Wait behind the fetch, including a slow one. Only the thread that fills the cache fetches. */
    public fun check(): UpgradeCheckOutcome = reading.withLock {
        val beta = settings.read()?.beta == true
        val now = clock()
        val recent = byChannel[beta]?.takeIf { now - it.completed in 0L until MIN_GAP_MS }
        val result = recent?.snapshot ?: read(now, beta).also { byChannel[beta] = Recent(clock(), it) }
        last.set(result)
        UpgradeCheckOutcome.Done(result)
    }

    private fun read(startedAt: Long, beta: Boolean): UpgradeSnapshot {
        val answer = Cancellables.runCatchingCancellable { if (beta) channel.newest(beta = true) else stable() }
        val failure = answer.exceptionOrNull()
        return when (val read = answer.getOrNull()) {
            is Upgraded.Ok -> UpgradeSnapshot(UpgradeReadState.READ, read.value, startedAt, null)
            is Upgraded.Refused -> notRead(read.reason)
            null -> notRead(failure?.let { SafeFailureText.render(it) } ?: "the read did not finish")
        }
    }

    /** The stable channel's newest, off the published launcher, which needs a folder to be checked in. */
    private fun stable(): Upgraded<String> {
        val staging = Files.createTempDirectory(CHECK_STAGING_PREFIX)
        try {
            return release.latest(ReleaseUrls.base(null, env("SPLICE_RELEASE_BASE_URL"), env), staging)
        } finally {
            discard(staging)
        }
    }

    private fun notRead(reason: String) = UpgradeSnapshot(UpgradeReadState.NOT_READ, null, null, reason)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun discard(path: Path) {
        if (Files.exists(path)) path.deleteRecursively()
    }
}
