// NEW: the service every mode implements and the types of its call, session, answer and management routes
// (modes/README.md, "The contract"). splice finds each mode's class through java.util.ServiceLoader, from the
// META-INF/services entry the splice.mode plugin writes from the manifest's handler.
package splice.modes.api

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.server.ModRequest
import splice.core.server.ModResponse

/** One mode's code: it answers a call of one of its tools, may give the content of a resource its manifest declares,
 *  may answer management routes under `/api/`, and may answer a team server's key holders under
 *  `/server/mod/<name>/...`. A mode class has a public no-argument constructor, so the ServiceLoader can make it. */
public interface Mode {
    /** The answer to [call], a text or an error the model reads. A handler that throws is answered for it:
     *  "mode <name> failed: <exception class>", as an error. A request-lifecycle-only mode with no tools may keep the
     *  default error answer. */
    public fun answer(call: ModeCall): ModeAnswer = ModeAnswer.Error("this mode declares no tool ${call.tool}")

    /** The content of the resource [uri], for one the manifest declares with no `file`; null when this mode has none
     *  to give for it. Only an mcp mode is asked, and only for a resource its manifest lists. */
    public fun resource(uri: String): String? = null

    /** The management routes this mode answers, each a method and an exact path under `/api/`. */
    public val routes: List<ModeRoute> get() = emptyList()

    /** The answer to [request], asked of a team server's listener under `/server/mod/<name>/...` by a key holder, who
     *  [ModRequest.caller] names; null when this mode has no such path (a 404). Asked only when splice.toml's
     *  `[modes.<name>] server_routes` is true, and with `server_admin_only` only for an admin. A handler that throws is
     *  answered for it, 500 "mode <name> failed: <exception class>". */
    public fun serve(request: ModRequest): ModResponse? = null
}

/** One call: the tool's name as the manifest writes it (`say_back`, never the offered `mcp__…` name), its input as
 *  the model wrote it, the session it is for, and the mode's own store. */
public data class ModeCall(
    val tool: String,
    val input: JsonObject,
    val session: ModeSession,
    val store: ModeStore,
)

/** A call's answer: a [Text] the model reads as the tool's result, or an [Error] it reads as a failed one. */
public sealed class ModeAnswer {
    /** What the model reads. */
    public abstract val text: String

    /** The tool's result. */
    public data class Text(override val text: String) : ModeAnswer()

    /** A failed call, which the model reads as an error result. */
    public data class Error(override val text: String) : ModeAnswer()
}

/** One mode's text per session, by the session's id. Each mode has a store of its own. */
public interface ModeStore {
    /** What this mode last wrote for [session], or null when it wrote nothing. */
    public fun read(session: String): String?

    /** Keeps [text] for [session], in place of what was there; it is on disk when this returns. */
    public fun write(session: String, text: String)
}

/** The session: [id] is the id `/api/sessions` gives it, [folder] its working folder when splice knows it, [head]
 *  the head it runs on, [model] the model its request names, and [caller] the claimed source, never an identity.
 *  A missing or unrecognized caller is null. For MCP, [id] is the client's session id, [folder] is null, and
 *  [model] and any missing [id] or [head] are empty. */
public data class ModeSession(
    val id: String,
    val folder: String?,
    val head: String,
    val model: String,
    val caller: ModeCaller?,
)

/** Who sends a session's requests. [wire] is the word a manifest's `[callers] off` and `GET /api/modes` use. */
public enum class ModeCaller(public val wire: String) {
    /** Claude Code on splice's door: plain `claude`, here or through another machine's door. */
    DOOR("door"),

    /** A head's own command, e.g. `claude-astra`. */
    HEAD("head"),

    /** Claude Desktop's own sessions, whose requests carry Desktop's key. */
    DESKTOP("desktop"),
}

/** A route: its [method] (`GET`, `PUT`, ...), its exact [path] (under `/api/`), and what answers it. */
public data class ModeRoute(
    val method: String,
    val path: String,
    val handler: ModeRouteHandler,
)

/** What answers a route's request. A handler that throws is answered with a 500 that names the exception's class. */
public fun interface ModeRouteHandler {
    public fun handle(request: ModeRequest): ModeResponse
}

/** One request: its method and path, its query parameters (the first value of each), its JSON body or null when it
 *  has none, and the mode's store. */
public data class ModeRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val body: JsonElement?,
    val store: ModeStore,
)

/** The answer: an HTTP status and a JSON body. */
public data class ModeResponse(val status: Int, val body: JsonElement)
