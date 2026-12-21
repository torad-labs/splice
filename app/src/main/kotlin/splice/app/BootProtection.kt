package splice.app

import splice.client.resume.MovingTrust
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.storage.config.StatePaths
import splice.storage.io.DirectoryListing
import splice.storage.io.FileTightening
import splice.storage.io.SecureFile
import splice.topology.TopologyBackupName
import java.nio.file.Path

internal class BootProtection(private val listing: DirectoryListing) {
    /** The line the persistent logger says about [logsDir], or null when the dir exists and is owner-only.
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
}
