// NEW: desktop-3p-parity (Nov 23, 2026). What the stdio MCP bridge (`splice mcp stdio`) speaks to: a server at a URL,
// reached over MCP's streamable HTTP or the older HTTP+SSE transport. Claude Desktop starts only stdio servers from
// `claude_desktop_config.json`, so the bridge is the stdio server it starts, and each message it reads on stdin is
// handed to one of these.
package splice.mcp.harness.stdio

import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import java.net.URI

/** Where a bridged server is: its [url], the [headers] each request carries (the MCP access key for a server Splice
 *  hosts, the person's own for theirs; never printed), and whether it speaks the older HTTP+SSE transport. */
public data class McpStdioTarget(
    public val url: URI,
    public val headers: Map<String, String>,
    public val legacySse: Boolean = false,
)

/** What became of one message handed to the server. */
public sealed class McpStdioSent {
    /** The server took it; whatever it answered went out. */
    public data object Delivered : McpStdioSent()

    /** The server answered with HTTP [status], which is not a reply. */
    public data class Refused(public val status: Int) : McpStdioSent()

    /** The server took a request and answered with no reply to it: an empty or non-JSON body. */
    public data object Unanswered : McpStdioSent()
}

/** One server the bridge speaks to. Every member may throw IOException when the server can't be reached. */
public interface McpStdioTransport {
    /** Whatever must exist before the first message: the older transport's event stream and the address it names.
     *  Why it could not, in words safe to print, or null when it could. */
    public suspend fun open(out: TerminalOutput): String?

    /** [message] and its original [wire] spelling; what the server answers is written to [out]. */
    public suspend fun send(message: JsonObject, wire: String, out: TerminalOutput): McpStdioSent

    /** What the server sends on its own (notifications, its requests), written to [out] until the stream ends. */
    public suspend fun listen(out: TerminalOutput)

    /** The session ended and every stream closed. */
    public suspend fun close()
}
