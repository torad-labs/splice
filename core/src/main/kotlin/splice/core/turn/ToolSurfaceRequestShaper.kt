package splice.core.turn

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

public sealed class ToolShapeOutcome {
    public abstract val declaredToolsCount: Int
    public abstract val filteredToolsCount: Int

    public data class Shaped(
        public val request: JsonObject,
        override val declaredToolsCount: Int,
        override val filteredToolsCount: Int,
    ) : ToolShapeOutcome()

    public data class Refused(
        public val reason: String,
        override val declaredToolsCount: Int,
        override val filteredToolsCount: Int,
    ) : ToolShapeOutcome()
}

private const val DECLARATIONS = "tools"
private const val FUNCTIONS = "functions"
private const val CHOICE_KEY = "tool_choice"
private const val LEGACY = "function_call"
private const val ALLOWED = "allowed_tools"
private const val REQUIRED_CHOICE = "required"
private const val POLICY_CONTEXT = "under active session tool-surface policy"

/** Shapes a copy of the request. Even when declarations must remain intact, forced choices
 * are checked against the *allowed* count, not the number sent on the wire. */
internal object ToolSurfaceRequestShaper {
    fun shapeAnthropicRequest(raw: JsonObject, policy: ToolSurfaceRules): ToolShapeOutcome =
        Request(raw, policy, chat = false).shape()

    fun shapeOpenAiChatRequest(raw: JsonObject, policy: ToolSurfaceRules): ToolShapeOutcome =
        Request(raw, policy, chat = true).shape()

    private class Request(raw: JsonObject, private val policy: ToolSurfaceRules, private val chat: Boolean) {
        private val body = raw.toMutableMap()
        private var declared = 0
        private var filtered = 0

        // Kept apart by declaration list: a surviving legacy function cannot satisfy a choice among `tools`.
        private val allowed = mutableMapOf<String, Set<String>>()

        fun shape(): ToolShapeOutcome {
            val connector = serverConnector()
            declarations(DECLARATIONS)
            if (connector != null) {
                return ToolShapeOutcome.Refused("$connector is disallowed $POLICY_CONTEXT", declared, filtered)
            }
            if (chat) declarations(FUNCTIONS)
            val refusal = if (chat) chatChoice(CHOICE_KEY) ?: chatChoice(LEGACY) else anthropicChoice()
            if (refusal != null) return ToolShapeOutcome.Refused(refusal, declared, filtered)
            val messages = body["messages"] as? JsonArray
            val compactor = policy.resultCompactor
            if (messages != null && compactor != null) {
                body["messages"] = ToolResultMessages(policy, compactor).shape(messages, chat)
            }
            return ToolShapeOutcome.Shaped(JsonObject(body), declared, filtered)
        }

        // Anthropic expands these upstream. Inspect the original declarations, even if stripping is off.
        private fun serverConnector(): String? {
            if (chat || !policy.restrictsTools) return null
            val servers = body["mcp_servers"] ?: JsonNull
            val tools = body[DECLARATIONS] as? JsonArray
            return when {
                servers != JsonNull && (servers as? JsonArray)?.isEmpty() != true -> "mcp_servers"
                tools?.any { JsonScalars.strIfString((it as? JsonObject)?.get("type")) == "mcp_toolset" } == true ->
                    "mcp_toolset"
                else -> null
            }
        }

        private fun declarations(key: String) {
            val entries = body[key] as? JsonArray ?: return
            declared += entries.size
            val kept = entries.filter { entry -> name(entry as? JsonObject)?.let(policy::isToolAllowed) == true }
            allowed[key] = kept.mapNotNull { name(it as? JsonObject) }.toSet()
            if (policy.stripDisallowedFromRequest) {
                filtered += entries.size - kept.size
                if (kept.isEmpty()) body.remove(key) else body[key] = JsonArray(kept)
            }
        }

        private fun name(entry: JsonObject?): String? {
            val direct = named(entry)
            if (!chat) return direct ?: JsonScalars.strIfString(entry?.get("type")).ifBlank { null }
            val function = entry?.get("function") as? JsonObject
            val custom = entry?.get("custom") as? JsonObject
            // Never check one spelling but forward another when aliases disagree.
            return listOfNotNull(named(function), named(custom), direct).distinct().singleOrNull()
        }

        private fun named(entry: JsonObject?): String? = JsonScalars.strIfString(entry?.get("name")).ifBlank { null }

        private fun anthropicChoice(): String? {
            val choice = body[CHOICE_KEY] as? JsonObject ?: return null
            return when (val type = JsonScalars.strIfString(choice["type"])) {
                "tool" -> forced(named(choice), CHOICE_KEY)
                "any" -> if (allowedFor(CHOICE_KEY).isEmpty()) none(type) else null
                "auto" -> automatic(CHOICE_KEY)
                else -> null
            }
        }

        private fun chatChoice(key: String): String? {
            val value = body[key] ?: return null
            val choice = value as? JsonObject
            return when {
                choice != null && JsonScalars.strIfString(choice["type"]) == ALLOWED -> nested(key, choice)
                choice != null -> forced(name(choice), key)
                JsonScalars.strIfString(value) == REQUIRED_CHOICE ->
                    if (allowedFor(key).isEmpty()) none(REQUIRED_CHOICE) else null
                JsonScalars.strIfString(value) == "auto" -> automatic(key)
                else -> null
            }
        }

        private fun nested(key: String, choice: JsonObject): String? {
            val spec = choice[ALLOWED] as? JsonObject
            val tools = spec?.get(DECLARATIONS) as? JsonArray
            if (tools == null) return "Invalid allowed_tools $POLICY_CONTEXT"
            val names = tools.map { name(it as? JsonObject) }
            val denied = names.filterNotNull().firstOrNull { !policy.isToolAllowed(it) }
            val offered = allowedFor(key)
            val kept = tools.filterIndexed { index, _ -> names[index] in offered }
            val mode = JsonScalars.strIfString(spec["mode"])
            return when {
                denied != null -> forced(denied, key)
                null in names -> "Invalid allowed_tools $POLICY_CONTEXT"
                kept.isEmpty() && mode == REQUIRED_CHOICE -> none(REQUIRED_CHOICE)
                else -> {
                    val subset = JsonObject(spec + (DECLARATIONS to JsonArray(kept)))
                    body[key] = JsonObject(choice + (ALLOWED to subset))
                    null
                }
            }
        }

        private fun automatic(key: String): String? {
            if (definitions(key) !in body) body.remove(key)
            return null
        }

        /** The list a choice at [key] picks from: `function_call` the legacy functions, `tool_choice` the tools. */
        private fun definitions(key: String): String = if (key == LEGACY) FUNCTIONS else DECLARATIONS

        private fun allowedFor(key: String): Set<String> = allowed[definitions(key)].orEmpty()

        private fun forced(name: String?, key: String): String? = when {
            name == null -> "Missing tool name in $key $POLICY_CONTEXT"
            !policy.isToolAllowed(name) ->
                "Tool '$name' named in $key is disallowed by active session tool-surface policy"
            else -> null
        }

        private fun none(type: String): String =
            "tool_choice '$type' requires at least one allowed tool, but none remain $POLICY_CONTEXT"
    }
}
