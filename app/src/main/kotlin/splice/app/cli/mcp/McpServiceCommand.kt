package splice.app.cli.mcp

import splice.app.cli.AdminSupport
import splice.client.mcp.McpServiceCompatibility
import splice.client.mcp.McpServiceRegistry
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import splice.topology.TopologyStatePaths

internal const val MCP_SERVICE_USAGE =
    "status [--json] | import [--from SOURCE|all] [--server NAME]... | " +
        "sync [--to HARNESS|all] [--import] | $MCP_STDIO_USAGE | " +
        "install NAME (--script FILE [--command COMMAND] | --launch-file FILE | --endpoint URL) " +
        "[--codex-home DIR] (temple process installs also require --url URL)"

// why: the refresh call is bounded after the registration has already been persisted.
private const val SERVICE_REFRESH_MS = 90_000

/** Routes `splice mcp` subcommands: user MCP status/import/sync across harnesses, plus durable
 *  MCP service registration (`install NAME ...`). */
internal class McpServiceCommand(
    private val out: TerminalOutput = TerminalOutput(::println),
    private val err: TerminalOutput = TerminalOutput(System.err::println),
    private val env: EnvReader = EnvReader(System::getenv),
) {
    private val requestParser = McpServiceRequestParser()
    private val registration = McpServiceRegistration(env)
    private val harnessCli = McpHarnessCli(out, err, env)

    suspend fun run(args: List<String>): Int = when (args.firstOrNull()) {
        "stdio" -> McpStdioCommand(err = err, env = env).run(args.drop(1))
        "status", "import", "sync" -> harnessCli.run(args)
        else -> register(args)
    }

    private fun register(args: List<String>): Int {
        val parsed = requestParser.parse(args)
        val wanted = parsed.request
        if (wanted == null) {
            err.line(parsed.error ?: "usage: splice mcp $MCP_SERVICE_USAGE")
            return 2
        }
        val label = "${McpServiceCompatibility.displayName(wanted.name)} MCP"
        return try {
            val home = AdminSupport.home()
            val source = McpServiceRegistry(home, env, TopologyStatePaths(env, home).current())
            registration.persist(source, wanted)
            refresh(label)
        } catch (failure: java.io.IOException) {
            err.line("$label was not registered (${failure::class.simpleName}); no credential values were printed.")
            1
        }
    }

    private fun refresh(label: String): Int {
        val key = (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key
        val read = key?.let {
            val url = "http://127.0.0.1:${AdminSupport.controlPort(env)}/api/mcp/services/refresh"
            ControlPlaneClient.post(url, it, "{}", SERVICE_REFRESH_MS)
        }
        return when {
            read == null || read == PostReading.NotConnected -> {
                out.line("$label registered durably. Splice takes it up at its next daemon boot.")
                0
            }
            read is PostReading.Answered && read.reply.status == HttpStatus.OK -> {
                out.line("$label registered and its client entries refreshed through Splice.")
                0
            }
            else -> {
                err.line("$label is registered, but the live refresh did not complete. Retry the same install.")
                1
            }
        }
    }
}
