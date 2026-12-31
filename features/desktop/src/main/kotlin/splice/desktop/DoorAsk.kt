package splice.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.model.ClientWindow
import splice.core.util.JsonScalars
import splice.head.port.ProjectWitness

/** The window and optional local project witness supplied by this door, never by the request body. */
public data class DoorAdmission(public val window: Long?, public val project: ProjectWitness?)

/** What a door turn asks: its body, the model it names, the session it is a turn of, whether it is an auto-mode
 *  security review ([autoModeReview]), and, for a request of Claude Desktop's app mode, what the request reveals
 *  about the Code tab's window ([appWindow]) and which revision of splice's configuration that Desktop loaded
 *  ([appRevision]). [launched] is the provider of the command that started the session, and [subagent] whether a
 *  subagent asks. */
public data class DoorAsk(
    public val request: JsonObject,
    public val model: String,
    public val session: String?,
    public val appWindow: ClientWindow? = null,
    public val appMode: Boolean = false,
    public val appRevision: String? = null,
    public val autoModeReview: Boolean = false,
    public val admission: DoorAdmission? = null,
    public val launched: String? = null,
    public val subagent: Boolean = false,
) {
    /** Whether the request offers the model no tool: a side call, such as a title or a summary. */
    public val toolless: Boolean get() = (request[REQUEST_TOOLS] as? JsonArray).isNullOrEmpty()

    /** Whether this is Claude Code's model check: one token, not streamed (desktop-door.md's table). It is sent at
     *  start-up, where no one reads the answer, and before a model switch, where a failure refuses the switch. */
    public val probe: Boolean
        get() = JsonScalars.long(request, REQUEST_MAX_TOKENS) == 1L &&
            JsonScalars.str(request, REQUEST_STREAM) != "true"

    /** The body as a head takes it: the same request, asking for [upstream], the ID that head runs the model as. */
    public fun asking(upstream: String): JsonObject = JsonObject(request + (REQUEST_MODEL to JsonPrimitive(upstream)))
}

internal const val REQUEST_MODEL: String = "model"
private const val REQUEST_MAX_TOKENS = "max_tokens"
private const val REQUEST_STREAM = "stream"
private const val REQUEST_TOOLS = "tools"
