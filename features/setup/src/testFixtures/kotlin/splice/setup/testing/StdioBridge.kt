package splice.setup.testing

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.mcp.harness.McpHarnessSyncSeams
import splice.setup.mcp.McpStdioCommand
import splice.setup.mcp.McpStdioPipes
import splice.setup.mcp.stdio.McpStdioResolution
import splice.setup.mcp.stdio.McpStdioTargets
import splice.storage.config.StatePaths
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

/** `splice mcp stdio` for a home of a test's own. */
public class StdioBridge(
    private val env: EnvReader,
    private val home: Path,
    private val seams: McpHarnessSyncSeams,
) {
    /** The command's exit code after [server]'s requests in [input] are answered on [output]. */
    public suspend fun run(server: String, input: InputStream, output: OutputStream, err: TerminalOutput): Int =
        McpStdioCommand(err, env, home, seams, McpStdioPipes(input, output)).run(listOf(server))

    /** The command the bridge starts for [server], or null when it reaches it at an address or not at all. */
    public fun starts(server: String, paths: StatePaths): List<String>? =
        (McpStdioTargets(home, paths, env, LogSink {}, seams).resolve(server) as? McpStdioResolution.Started)?.command

    /** Why [server] is not bridged, or null when it is. */
    public fun refusal(server: String, paths: StatePaths): String? =
        (McpStdioTargets(home, paths, env, LogSink {}, seams).resolve(server) as? McpStdioResolution.Missing)?.why
}
