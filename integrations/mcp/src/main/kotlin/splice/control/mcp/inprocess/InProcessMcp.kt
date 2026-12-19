// NEW: modes-mcp (Nov 21, 2026) — an MCP server the daemon answers itself. Every hosted server until now is a child
// process a person declared in their own Claude Code config. A mode whose kind is mcp (modes/README.md) is code inside
// splice: its server has no process to start, no listing to cache and no crash to back off from. This is the port the
// host asks, and it knows nothing of modes: :integrations-mcp may not see :modes-api (gradle/module-law.txt), so the
// app supplies the servers.
package splice.control.mcp.inprocess

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** One MCP server answered in process: what a client is told of its tools and resources, and its answers. Every value
 *  is the MCP wire shape as the client reads it, so what a server puts in a `_meta` reaches the client untouched. */
public interface InProcessMcpServer {
    /** The session header returned on initialize. Stateless servers keep an existing id on reconnect. */
    public fun initializeSession(previous: String?): String = previous ?: UUID.randomUUID().toString()

    /** `tools/list`'s `tools`: each `{name, description, inputSchema}`, with its `_meta` when it has one. */
    public fun tools(): JsonArray

    /** `tools/call`'s result for [tool] called with [arguments]: `{content, isError}`. [session] is the client's MCP
     *  session id, the only name the transport has for who is calling. */
    public suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject

    /** Whether HTTP requests for this server must be decoded as UTF-8 without replacement. */
    public val requiresUtf8: Boolean get() = false

    /** Reads the original request, or returns null to use the host's JSON-RPC reader. */
    public fun readDocument(document: String): DocumentRead? = null

    /** A server-specific read; a null [message] refuses the request without trying another parser. */
    public data class DocumentRead(val message: JsonObject?)

    /** `resources/list`'s `resources`: each `{uri, name, mimeType}`, with its `_meta` when it has one. */
    public fun resources(): JsonArray

    /** Local resources can be read immediately, as before. */
    public fun read(uri: String): JsonArray? = null

    /** `resources/read`'s `contents` for [uri]. Null means unknown, not a failed render. */
    public suspend fun read(uri: String, session: String?): JsonArray? = read(uri)

    /** The resource exists but its owner could not render it. */
    public class ReadFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** What the server tells a client of how to use it, which `initialize` gives as its `instructions`; null says
     *  nothing. */
    public fun instructions(): String? = null
}

/** The servers this daemon answers itself. [server] is the one called [name] for a client on [head] (the head its
 *  launch entry names, null for a client that named none) that says it is [caller] (`door`, `head` or `desktop`, null
 *  when its entry says nothing), or null when there is none for that client: the name is then a hosted server's, or
 *  nobody's, and the host answers as it always has. */
public fun interface InProcessMcp {
    /** Called before [server] on a suspending request so an on-demand server can wake up. */
    public suspend fun prepare(name: String, head: String?, caller: String?) {}

    public fun server(name: String, head: String?, caller: String?): InProcessMcpServer?
}
