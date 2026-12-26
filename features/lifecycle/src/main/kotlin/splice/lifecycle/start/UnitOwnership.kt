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
import splice.storage.config.ConfigPaths
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The home, control endpoint, state root and configuration file resolved by the service, not the calling shell. */
internal data class UnitDaemon(
    val home: Path,
    val controlPort: Int,
    val stateDir: Path = StatePaths(envReader = EnvReader { null }, homeDir = home).stateDir,
    val configFile: Path = ConfigPaths().topology(EnvReader { name -> home.toString().takeIf { name == "HOME" } }),
)

/** The [UnitDaemon] behind [unit], or null when its environment cannot be read. A test names a unit's daemon
 *  with a lambda; [SystemdUnitDaemon] asks the unit manager. */
internal fun interface UnitDaemonReader {
    operator fun invoke(unit: String): UnitDaemon?

    /** Read-only discovery for a launch that will not start, restart or stop a service. */
    fun forExisting(config: Path): UnitDaemonReader = this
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
    private val selected: Path,
) {
    private val daemon by lazy { unitDaemon(unit) }

    /** A state selector can simply repeat the installed root (including a legacy root or a symlink to it).
     *  Only a real, matching directory is evidence of that; the home and port still have to match in [of]. */
    fun namesState(): Boolean {
        val theirs = daemon ?: return false
        return try {
            selected.toRealPath() == theirs.stateDir.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("unit_ownership.resolve_state", failure)
            false // A missing or unreadable directory cannot establish that a selector is redundant.
        }
    }

    /** An ambient config-root variable (XDG_CONFIG_HOME) that resolves to the very file the unit's daemon reads, from
     *  the same home and the same state root, selects nothing: the shell would read what the service reads. Any
     *  other file, home or state is a separate install, and an unreadable manager proves nothing. The port follows
     *  from the file, the state and the home, and [of] still compares it before anything is changed. */
    fun namesConfig(config: Path): Boolean {
        val theirs = daemon ?: return false
        return sameDirectory(config, theirs.configFile) &&
            sameDirectory(selected, theirs.stateDir) &&
            sameDirectory(UserHome.dir(envReader), theirs.home)
    }

    /** A port variable that repeats the port the unit's daemon serves, from the same home and the same state root,
     *  selects nothing either: Claude Desktop's launcher exports it to every session it starts. */
    fun namesPort(raw: String?): Boolean = raw?.toIntOrNull()?.let(::of) == UnitOwnership.Ours

    /** Unknown ownership cannot prove that an explicitly selected port is independent. */
    fun mayServe(port: Int): Boolean = daemon?.let { it.controlPort == port } ?: true

    fun separateHome(port: Int): Boolean {
        val theirs = daemon ?: return false
        return theirs.controlPort != port && !sameDirectory(UserHome.dir(envReader), theirs.home)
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
            "it uses state ${theirs.stateDir}, and this shell's is $selected"
                .takeUnless { sameDirectory(selected, theirs.stateDir) },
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
