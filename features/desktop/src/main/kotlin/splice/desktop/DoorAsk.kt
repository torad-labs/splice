package splice.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.client.ActiveHistory
import splice.core.failure.OtherModels
import splice.core.model.ClientWindow
import splice.head.ModelProbe
import splice.head.port.ProjectWitness

/** The window and optional local project witness supplied by this door, never by the request body, and the models
 *  its caller could ask in place of the one this turn asked ([others]). */
public data class DoorAdmission(
    public val window: Long?,
    public val project: ProjectWitness?,
    public val others: OtherModels? = null,
)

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
        get() = ModelProbe().matches(request)

    /** Send and count share the active conversation and the provider's model ID. */
    public fun asking(upstream: String): JsonObject =
        JsonObject(ActiveHistory().project(request) + (REQUEST_MODEL to JsonPrimitive(upstream)))
}

internal const val REQUEST_MODEL: String = "model"
private const val REQUEST_TOOLS = "tools"
