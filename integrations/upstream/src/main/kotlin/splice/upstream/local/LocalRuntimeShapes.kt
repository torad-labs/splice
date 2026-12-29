// NEW: split from LocalRuntimeProbe — runtime JSON shapes and capability readings.
package splice.upstream.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars

internal const val PING_TOOL = "ping"

/** Ollama's `/api/show` answer for one model name, or null when it gives none. */
internal fun interface OllamaModelCard {
    fun read(id: String): JsonObject?
}

/** Runtime JSON shapes, separate from the transport and declaration verdicts. */
internal class LocalRuntimeShapes {
    fun lmStudioShaped(body: JsonObject): Boolean =
        (body["data"] as? JsonArray)?.filterIsInstance<JsonObject>()?.any { it["max_context_length"] != null } == true

    fun ollamaReading(
        id: String,
        show: JsonObject?,
        served: Long?,
        inferred: Set<String>,
        serverDefault: Lazy<Long?>,
    ): LocalModel {
        val max = ollamaCard(show)
        val numCtx = ollamaNumCtx(show)
        val cap = max?.takeIf { it > 0 } ?: Long.MAX_VALUE
        // the window an unloaded model with no num_ctx will be given: the server default, capped by its card
        val unloaded = serverDefault.takeIf { served == null && numCtx == null }
            ?.value
            ?.coerceAtMost(cap)
        // num_ctx, capped by the card, is the best unloaded window, then the server default. Only an undeclared row
        // falls back to the card.
        val fallback = numCtx?.takeIf { it > 0 }?.coerceAtMost(cap) ?: unloaded
            ?: max.takeIf { id in inferred || id.removeSuffix(":latest") in inferred }
        return LocalModel(
            id,
            served ?: fallback?.takeIf { it > 0 },
            ollamaDetail(max, numCtx, served, unloaded),
            ceiling = max,
            tools = show?.let { reportsTool(it, "tools") },
            reasoning = show?.let(::reportsThinking),
            serverDefault = unloaded != null,
        )
    }

    /** What Ollama said about one model's window, in the order the verdict weighs it; null when it said nothing. */
    fun ollamaDetail(card: Long?, numCtx: Long?, served: Long?, unloaded: Long?): String? = listOfNotNull(
        card?.let { "model card context_length $it" },
        numCtx?.let { "num_ctx $it" },
        served?.let { "loaded with context $it" },
        unloaded?.let { "not loaded; the server's default window, read from a loaded model, gives it $it" },
    ).joinToString(", ").ifEmpty { null }

    /** The model card's context_length: the most the model allows, not what it is served. */
    fun ollamaCard(show: JsonObject?): Long? {
        val info = show?.get("model_info") as? JsonObject
        val architecture = info?.entries?.firstOrNull { it.key.endsWith(".context_length") }
        return (architecture?.value as? JsonPrimitive)?.longOrNull
    }

    /** The modelfile's num_ctx, which Ollama loads the model with, or null when it sets none. */
    fun ollamaNumCtx(show: JsonObject?): Long? = JsonScalars.str(show, "parameters")
        ?.lineSequence()
        ?.firstOrNull { it.trim().startsWith("num_ctx") }
        ?.substringAfter("num_ctx")?.trim()?.toLongOrNull()

    /** The server's default window, from the loaded models: one whose modelfile sets no num_ctx and that serves less
     *  than its card was given exactly that default (Ollama caps a window at the card). Null when none shows it. */
    fun ollamaServerDefault(running: Map<String, Long>, show: OllamaModelCard): Long? =
        running.entries.mapNotNull { (name, window) ->
            val reading = show.read(name) ?: return@mapNotNull null
            val card = ollamaCard(reading)
            window.takeIf { ollamaNumCtx(reading) == null && card != null && it in 1 until card }
        }.maxOrNull()

    /**
     * LM Studio's v1 listing (https://lmstudio.ai/docs/developer/rest/list): `models[]`, each with `key` and
     * `loaded_instances[].id`, and `capabilities` holding `trained_for_tool_use` and an optional `reasoning`
     * `{allowed_options, default}` that is "absent when no reasoning config is exposed". Keyed by every id a model
     * answers to. A model whose options are only "off" cannot think; an absent `reasoning` says nothing, so null.
     * Empty when the path does not answer with that shape: LM Studio before 0.4 answers an unknown path with an
     * error object.
     */
    fun lmStudioCapabilities(body: JsonObject?): Map<String, LocalModel> =
        (body?.get("models") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().flatMap { m ->
            val caps = m["capabilities"] as? JsonObject
            val options = ((caps?.get("reasoning") as? JsonObject)?.get("allowed_options") as? JsonArray)
                ?.mapNotNull { JsonScalars.str(it) }
            val model = LocalModel(
                JsonScalars.strOrEmpty(m["key"]),
                null,
                tools = (caps?.get("trained_for_tool_use") as? JsonPrimitive)?.booleanOrNull,
                reasoning = options?.any { it != "off" },
            )
            val instances = (m["loaded_instances"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            (listOf(model.id) + instances.map { JsonScalars.strOrEmpty(it["id"]) }).map { it to model }
        }.filter { it.first.isNotEmpty() }.toMap()

    /** Ollama's documented `thinking.values` first, where `[false]` means none; else its capability list. */
    fun reportsThinking(show: JsonObject): Boolean? {
        val values = (show["thinking"] as? JsonObject)?.get("values") as? JsonArray
        return values?.any { it != JsonPrimitive(false) } ?: reportsTool(show, "thinking")
    }

    /** What the model cannot do that a row needs: tools always, thinking where the provider asks for it. */
    fun refusedCapability(model: LocalModel, thinks: Boolean): String? = noTools(model) ?: noThinking(model, thinks)

    /** A provider that asks its rows to think (`reasoning_effort = true`) cannot serve one the runtime says can't. */
    fun noThinking(model: LocalModel, thinks: Boolean): String? =
        "reasoning_effort = true asks it to think, and the runtime reports no thinking support for it"
            .takeIf { thinks && model.reasoning == false }

    /** Claude Code drives every turn through tools; only a runtime that SAYS the model has none refuses a row. */
    fun noTools(model: LocalModel): String? =
        "the runtime reports no tool support for it, and every turn needs tools".takeIf { model.tools == false }

    /** True or false when [body] carries a capability list ([name] in it or not); null when it carries none. */
    fun reportsTool(body: JsonObject, name: String): Boolean? =
        (body["capabilities"] as? JsonArray)?.any { JsonScalars.str(it) == name }

    fun pingTool(): JsonObject = buildJsonObject {
        put("type", "function")
        put(
            "function",
            buildJsonObject {
                put("name", PING_TOOL)
                put("description", "Answers pong.")
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {})
                        put("required", buildJsonArray {})
                    },
                )
            },
        )
    }
}
