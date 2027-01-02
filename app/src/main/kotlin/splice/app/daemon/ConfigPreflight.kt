// NEW: check-config reports even a finding that only leaves a part off. An older upgrade must stop before
// activating a build on a file the old version cannot boot on again.
package splice.app.daemon

import splice.app.Handoff
import splice.app.SocketHandoff
import splice.core.terminal.TerminalOutput
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import splice.lifecycle.restart.RestartParts
import splice.lifecycle.restart.RestartRefusal
import splice.lifecycle.restart.RestartTaken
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
        seen.sayOff(said)
        return if (seen.topology?.off.isNullOrEmpty()) 0 else CONFIG_REFUSED_EXIT
    }

    /** Null when a daemon started now would boot; why it would not otherwise, asked by `POST /api/daemon/restart` in
     *  the running daemon. The next daemon is handed the same sockets this one was, so they are checked as its boot
     *  will check them. */
    fun restart(alreadyOff: List<SwitchedOff>, agreed: Set<String>): RestartTaken.Refused? {
        val seen = inspect()
        val refusal = seen.refusal ?: seen.topology?.let(::socketsRefusal)
        if (refusal != null) return RestartTaken.Refused(refusal, RestartRefusal.NEXT_WOULD_NOT_BOOT)
        val losing = RestartParts().newlyOff(seen.topology?.off.orEmpty(), alreadyOff)
        if (losing.all { it.part in agreed }) return null
        val parts = losing.joinToString(", ") { it.part }
        return RestartTaken.Refused(
            "A restart would leave out $parts. Fix splice.toml first or run splice restart --leave-out-broken.",
            RestartRefusal.NEXT_WOULD_NOT_BOOT,
            losing,
        )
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
        val bytes = try {
            Files.readAllBytes(path)
        } catch (failure: NoSuchFileException) {
            return Inspected(if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) unreadableReason(failure) else null)
        } catch (failure: IOException) {
            return Inspected(unreadableReason(failure))
        }
        val boot = BootRead(env)
        return try {
            val read = TopologyLoader.inspect(path, bytes, boot.runtimes(), boot.beside())
            Inspected(null, read.warnings, read.topology)
        } catch (failure: TopologyRefusal) {
            Inspected(SafeFailureText.render(failure))
        }
    }

    /** What one read of splice.toml says: why boot refuses it, else nothing, and what boot serves past. */
    data class Inspected(
        val refusal: String?,
        val warnings: List<TopologyFinding> = emptyList(),
        val topology: Topology? = null,
    ) {
        fun sayOff(output: TerminalOutput) {
            offLines().forEach { output.line("splice: off: $it") }
        }

        /** Each part a start would leave out, as one line: the part, its line in the file, and why. */
        fun offLines(): List<String> = topology?.off.orEmpty().map { part ->
            val reason = if (part.inert) "unused setting: " + part.reason else part.reason
            TopologyFinding(part.part, reason, part.line).text()
        }
    }

    private fun unreadableReason(failure: IOException): String =
        "splice.toml cannot be read, so splice will not start: ${SafeFailureText.render(failure)}"
}
