package splice.setup.testing

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.setup.DaemonUp
import splice.setup.beside.DesktopProcessStarter
import splice.setup.beside.SideBySideDesktop
import java.nio.file.Path

/** Claude (Splice) as `splice launch claude-desktop` sets it up under [env], with the app's start only recorded. */
public class BesideDesktop(env: EnvReader, daemonUp: Boolean = false) {
    private val starts = mutableListOf<List<String>>()
    private val said = mutableListOf<String>()
    private val desktop = SideBySideDesktop(
        env = env,
        out = TerminalOutput {},
        err = TerminalOutput { said += it },
        daemon = DaemonUp { daemonUp },
        starter = DesktopProcessStarter { command, _ ->
            starts += command
            0
        },
    )

    /** Each command line that would have started the app. */
    public val launched: List<List<String>> get() = starts
    public val errors: List<String> get() = said
    public val profileDir: Path get() = desktop.profileDir()

    public fun prepareProfile(door: String): Path = desktop.prepareProfile(door)

    public fun launch(): Int = desktop.launch(emptyList())
}
