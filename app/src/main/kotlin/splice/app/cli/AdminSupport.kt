// NEW: shared helpers for the operator-facing CLI (status/dashboard/setup) — daemon liveness,
// browser open, self-jar discovery, mgmt-key read. Kept together so the commands read like a story.
// :app is wall-exempt for println (a terminal tool writes to stdout). The cold start and restart
// moved to features/lifecycle (LAYOUT-01); app composes them in LifecycleWiring.
package splice.app.cli

import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonFiles
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonSettings
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import java.nio.file.Path

internal object AdminSupport {

    private val files = DaemonFiles()
    private val health = DaemonHealth()

    /** The control port and supervisor unit, by the daemon's own TOML < state < env precedence —
     *  [DaemonSettings]'s, in integrations/daemon-client since LAYOUT-01. Its corrupt-TOML diagnostic
     *  goes to stderr: stdout belongs to the verb's own output. */
    private val settings = DaemonSettings(TerminalOutput(System.err::println))

    fun controlPort(envReader: EnvReader = EnvReader(System::getenv)): Int = settings.controlPort(envReader)

    fun supervisorUnit(envReader: EnvReader = EnvReader(System::getenv)): String = settings.supervisorUnit(envReader)

    fun controlPort(topology: Topology?, envReader: EnvReader = EnvReader(System::getenv)): Int =
        settings.controlPort(topology, envReader)

    /** True only when the listener answers splice's versioned HTTP health contract. */
    fun daemonUp(port: Int = controlPort()): Boolean = health.daemonUp(port)

    /** Relaunch this very build. The class loader resolves [SELF_CLASS_RESOURCE] in the jar containing
     *  the executable, or in an exploded classes directory (a dev build) where we use the installed copy.
     *  HD-18: java.class.path describes the launcher, not this class. Even a single jar can be an IDE or
     *  JUnit pathing wrapper whose manifest points at the real classes but lacks splice's Main-Class. */
    fun selfJar(): Path? {
        val loc = files.runningJar(SELF_CLASS_RESOURCE).onFailure {
            System.err.println(
                "splice: the running jar's own location did not parse (${SafeFailureText.render(it)}); " +
                    "reading the installed copy instead",
            )
        }.getOrNull()
        if (loc != null) return loc
        // DR-70: an unreadable installed jar is not a dev build. Return it so a launch reports the
        // actual access error rather than telling the operator that splice isn't installed.
        val installed = files.installedJar() ?: return null
        installed.failure?.let {
            println(
                "splice: ${installed.path} unreadable (${SafeFailureText.render(it)}); " +
                    "treating it as the installed jar; commands may fail until access is fixed",
            )
        }
        return installed.path
    }

    /** DR-86: reporter-side access probe for [selfJar]'s answer. The spawn consumer rightly gets
     *  the path and fails with the real error at use time — but doctor/status render a TABLE and
     *  must name the third state instead of printing OK for a jar they cannot stat. Null = readable. */
    fun jarAccessFailure(jar: Path): Throwable? = files.accessFailure(jar)

    /** DR-174: the mgmt-key read, absence and denied access kept apart — [MgmtKeyFile]'s, in
     *  integrations/daemon-client since LAYOUT-01; this delegate keeps app's call sites unchanged. */
    fun readMgmtKey(envReader: EnvReader = EnvReader(System::getenv)): MgmtKeyRead = MgmtKeyFile().read(envReader)

    fun home(): Path = UserHome.dir()

    // DR-70 (the DR-59 posture at CLI assembly): denied access to an auth file is not
    // logged-out — status/setup must not tell the operator to re-login through a chmod.
    fun authPresent(authFile: String): Boolean {
        val credential = files.credential(authFile) ?: return false
        credential.failure?.let {
            println(
                "splice: ${credential.path} unreadable (${SafeFailureText.render(it)}); " +
                    "treating the credential as present; fix access, not login",
            )
        }
        return true
    }
}

/** [AdminSupport]'s own class file, the resource selfJar() locates this build by. */
private const val SELF_CLASS_RESOURCE = "splice/app/cli/AdminSupport.class"
