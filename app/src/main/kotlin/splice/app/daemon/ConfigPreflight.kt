// NEW: `splice check-config` — the boot findings pass against the person's splice.toml, run by the build that is
// about to boot, and nothing else. An install that replaces a running daemon asks the NEW jar this before it
// stops the old one: a splice.toml the new build refuses must leave the old daemon running (fail-closed boot,
// the design rule). It reads and reports; it never writes, never starts a daemon and never offers a fix (`--fix` is
// ConfigFixOffer.fixAll). upgrade-compat (Nov 23, 2026): what boot serves past is printed as warnings, and exits 0.
package splice.app.daemon

import splice.app.Handoff
import splice.app.SocketHandoff
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException

/** The exit code that says "this build would refuse boot on your splice.toml". Distinct from 1 and 2, which an
 *  older jar's unknown-verb answer and a crash already use, so a caller can tell a refusal from a build that has
 *  no such verb. */
internal const val CONFIG_REFUSED_EXIT = 3

internal class ConfigPreflight(
    private val env: EnvReader,
    private val said: TerminalOutput = TerminalOutput(::println),
) {
    /** 0 when the file is absent or has no finding, with each warning printed; [CONFIG_REFUSED_EXIT] with every finding
     *  printed when it has any. */
    fun check(): Int {
        val seen = inspect()
        seen.refusal?.let { error ->
            said.line("splice: $error")
            return CONFIG_REFUSED_EXIT
        }
        if (seen.warnings.isNotEmpty()) {
            seen.warnings.forEach { said.line("splice: warning: ${it.text()}") }
            said.line("splice: splice boots past these; `splice check-config --fix` offers each one's fix")
        }
        return 0
    }

    /** Null when a daemon started now would boot; why it would not otherwise, asked by `POST /api/daemon/restart` in
     *  the running daemon. The next daemon is handed the same sockets this one was, so they are checked as its boot
     *  will check them. */
    fun refusal(): String? {
        val seen = inspect()
        return seen.refusal ?: seen.topology?.let(::socketsRefusal)
    }

    private fun socketsRefusal(topology: Topology): String? {
        val controlPort = TopologyStatePaths(env).controlPort(topology)
        return when (val handoff = SocketHandoff(env).resolve(topology, controlPort)) {
            is Handoff.Accepted -> null
            is Handoff.Refused ->
                "the next daemon would refuse the sockets systemd holds for it, so this one was left running. Run " +
                    "`splice restart` from a terminal, which lays them again from splice.toml:\n${handoff.listed()}"
        }
    }

    fun inspect(): Inspected {
        val path = TopologyLoader.configPath(env)
        val text = try {
            Files.readString(path)
        } catch (failure: NoSuchFileException) {
            return Inspected(if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) unreadableReason(failure) else null)
        } catch (failure: IOException) {
            return Inspected(unreadableReason(failure))
        }
        val dir = path.toAbsolutePath().parent ?: path
        val boot = BootRead(env)
        return when (val read = ConfigFindings.read(text, dir, dir, boot.runtimes(), boot.beside())) {
            is ConfigRead.Refused -> Inspected(SafeFailureText.render(TopologyRefusal(read.findings)))
            is ConfigRead.Ready -> Inspected(null, read.warnings, read.topology)
        }
    }

    /** What one read of splice.toml says: why boot refuses it, else nothing, and what boot serves past. */
    data class Inspected(
        val refusal: String?,
        val warnings: List<TopologyFinding> = emptyList(),
        val topology: Topology? = null,
    )

    private fun unreadableReason(failure: IOException): String =
        "splice.toml cannot be read, so splice will not start: ${SafeFailureText.render(failure)}"
}
