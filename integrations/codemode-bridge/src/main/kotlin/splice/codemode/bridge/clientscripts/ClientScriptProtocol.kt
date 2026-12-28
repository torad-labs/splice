package splice.codemode.bridge.clientscripts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** One message from the mod: ask for the script's next step, hand in finished calls, or stop the script. */
@Serializable
public data class ClientScriptRequest(
    /** The calls the mod still holds, so a step whose answer was lost on the way is sent again. */
    val have: List<String> = emptyList(),
    val results: List<ClientScriptResult> = emptyList(),
    val stop: Boolean = false,
    /** Identifies the mod invocation that can resend a finished result. Older mods omit it. */
    val delivery: String? = null,
)

/** A nested call's answer as Claude Code gave it. A refusal arrives as its text, which the script then reads. */
@Serializable
public data class ClientScriptResult(
    val id: String,
    val text: String = "",
    @SerialName("is_error") val isError: Boolean = false,
    /** The answer's images and documents, as Anthropic content blocks. */
    @SerialName("images") val media: List<JsonObject> = emptyList(),
    /** The tools a ToolSearch loaded, which Claude Code reports as names and not as text. */
    val loaded: List<String> = emptyList(),
)

@Serializable
public data class ClientScriptCall(val id: String, val name: String, val input: JsonObject)

/** What the mod does next: run [calls] and ask again, only ask again, or give [done] back as the tool's result. */
@Serializable
public data class ClientScriptStep(val calls: List<ClientScriptCall> = emptyList(), val done: String? = null)
