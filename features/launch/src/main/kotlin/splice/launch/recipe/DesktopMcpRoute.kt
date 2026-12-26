// NEW: Dec 21, 2026 — the MCP hub's servers for a session of Claude Desktop's Code tab. Desktop builds that command line
// itself and runs it through splice's launcher (desktop-launch.sh), never through /launch, so the launcher asks here
// for the words a launch on the door is given for its servers (DoorMcp), and puts them after the binary.
package splice.launch.recipe

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.process.LaunchOwners
import java.io.IOException

public class DesktopMcpRoute(
    private val launches: LaunchService?,
    private val owners: LaunchOwners,
    private val log: LogSink,
) {
    /** Answers the words one to a line, or nothing when the hub has none for the session: Claude Code then starts its
     *  own. The form names the launcher's process, which exec keeps for the session's program, the folder and config
     *  home it runs in, and the Claude Code it runs. [port] is the door's, which the launch's record names. */
    public suspend fun words(call: ApplicationCall, port: Int) {
        val fields = call.receiveParameters()
        val caller = LaunchCaller(cwd = fields["cwd"], launch = fields["launch"])
        val service = launches
        val args = if (service != null && recorded(caller.launch?.toLongOrNull(), port)) {
            val hub = service.desktopMcp(fields["config"], caller, fields["claude"].orEmpty())
            hub.warning?.let { log("[mcp-hub] a Claude Desktop session: ${LogSafe.str(it)}\n") }
            hub.args
        } else {
            emptyList()
        }
        call.respondText(args.joinToString("") { "$it\n" })
    }

    /** The hub places a session, and ends its servers with it, by the record of its launch; without one it would take
     *  the session for a stranger, so none is offered. */
    private fun recorded(pid: Long?, port: Int): Boolean {
        if (pid == null || pid <= 0) return false
        return try {
            owners.write(pid, CLAUDE_COMMAND, "http://127.0.0.1:$port/door", "session", "other")
            true
        } catch (failure: IOException) {
            HandledFailures.record("desktop_mcp_route.record_launch", failure, log)
            false
        } catch (failure: IllegalArgumentException) {
            // the process is gone, or its start cannot be read
            HandledFailures.record("desktop_mcp_route.record_launch", failure, log)
            false
        }
    }
}
