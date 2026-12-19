// NEW: V4-395 — whose a supervisor unit is. SupervisedStart.route refuses a shell that names its own daemon by
// an env selector, but a home that sets none (a second profile under its own HOME) reaches the everyday unit
// through it, and a restart then bounced a daemon that was nobody's business there (HOME=walk-home,
// control_port 31210, restarted splice.service on :3096). The check compares
// the invoking home with the daemon the unit runs: the same HOME and the same control port, or it is foreign.
package splice.lifecycle.start

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The home, control endpoint and state root resolved by the service, not the calling shell. */
internal data class UnitDaemon(
    val home: Path,
    val controlPort: Int,
    val stateDir: Path = StatePaths(envReader = EnvReader { null }, homeDir = home).stateDir,
)

/** The [UnitDaemon] behind [unit], or null when its environment cannot be read. A test names a unit's daemon
 *  with a lambda; [SystemdUnitDaemon] asks the unit manager. */
internal fun interface UnitDaemonReader {
    operator fun invoke(unit: String): UnitDaemon?
}

/** Whose the unit is, for one command that wants to act on it. */
internal sealed class UnitOwnership {
    /** The unit's daemon is this shell's home's: the same HOME and the same control port. */
    data object Ours : UnitOwnership()

    /** The unit runs another home's daemon, or cannot be shown to run this one's; [reason] says which. */
    data class Foreign(val reason: String) : UnitOwnership()
}

/** One route, one reading of the manager's environment. A later command gets a fresh route. */
internal class UnitOwner(
    unit: String,
    unitDaemon: UnitDaemonReader,
    private val envReader: EnvReader,
) {
    private val daemon by lazy { unitDaemon(unit) }

    /** A state selector can simply repeat the installed root (including a legacy root or a symlink to it).
     *  Only a real, matching directory is evidence of that; the home and port still have to match in [of]. */
    fun namesState(): Boolean {
        val theirs = daemon ?: return false
        val selected = StatePaths(envReader = envReader).stateDir
        return try {
            selected.toRealPath() == theirs.stateDir.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("unit_ownership.resolve_state", failure)
            false // A missing or unreadable directory cannot establish that a selector is redundant.
        }
    }

    /** A unit whose environment cannot be read is not shown to be ours. */
    fun of(port: Int): UnitOwnership {
        val theirs = daemon ?: return UnitOwnership.Foreign(
            "its environment could not be read, so it cannot be shown to run this home's daemon",
        )
        val ours = UserHome.dir(envReader)
        val differences = listOfNotNull(
            "it runs the daemon of ${theirs.home}, and this shell's home is $ours"
                .takeUnless { sameDirectory(ours, theirs.home) },
            "it serves the control port :${theirs.controlPort}, and this home's is :$port"
                .takeIf { theirs.controlPort != port },
        )
        return if (differences.isEmpty()) UnitOwnership.Ours else UnitOwnership.Foreign(differences.joinToString("; "))
    }

    /** The same directory under a symlinked or unnormalized spelling: two homes named differently are not two
     *  homes. A path that does not resolve is compared as written. */
    private fun sameDirectory(a: Path, b: Path): Boolean = resolved(a) == resolved(b)

    private fun resolved(path: Path): Path {
        if (!Files.exists(path)) return path.toAbsolutePath().normalize()
        return Cancellables.runCatchingCancellable { path.toRealPath() }.getOrElse { failure ->
            HandledFailures.record("unit_ownership.resolve_path", failure)
            path.toAbsolutePath().normalize()
        }
    }
}
