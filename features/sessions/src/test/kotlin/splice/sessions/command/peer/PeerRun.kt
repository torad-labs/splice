// The `splice peer` command run in this process: what it printed, how it exited, and the environment that points it at
// a stub control port.
package splice.sessions.command.peer

import kotlinx.coroutines.runBlocking
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.sessions.command.hook.StreamTerminal
import java.nio.file.Files
import java.nio.file.Path

internal data class PeerRun(val code: Int, val out: String, val err: String)

internal fun runPeer(
    args: List<String>,
    env: Map<String, String>,
    stdin: String = "",
    terminal: Boolean = true,
): PeerRun {
    val out = StringBuilder()
    val err = StringBuilder()
    val code = runBlocking {
        PeerCommand(
            out = TerminalOutput { out.appendLine(it) },
            err = TerminalOutput { err.appendLine(it) },
            env = EnvReader { env[it] },
            stdin = PeerStdin { stdin },
            terminal = StreamTerminal { terminal },
        ).run(args)
    }
    return PeerRun(code, out.toString(), err.toString())
}

internal fun peerEnvOf(dir: Path, port: Int): Map<String, String> {
    val state = Files.createDirectories(dir.resolve("state"))
    Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
    val config = dir.resolve("splice.toml")
    Files.writeString(config, "[daemon]\nstate_dir = \"${state.toAbsolutePath()}\"\n")
    return mapOf(
        "SPLICE_CONFIG" to config.toAbsolutePath().toString(),
        "SPLICE_STATE_DIR" to state.toAbsolutePath().toString(),
        "SPLICE_CONTROL_PORT" to port.toString(),
    )
}
