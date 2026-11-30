// NEW: v0.4.0 FEATURES.md §10 — the questions splice asks a user-managed local runtime, and
// nothing else — which runtime it is, which models it lists, how much context each carries, and
// (only when the operator asks, doctor --live) whether one tiny request streams and calls a tool.
// splice never downloads a model or manages the runtime's lifecycle; it validates what the
// operator's row declares against what the runtime reports and refuses a row that claims more.
//
// Endpoints (all user-managed runtimes speak the openai-chat dialect for turns):
//   Ollama    GET /api/version, GET /v1/models, POST /api/show {model} -> model_info.<arch>.context_length
//             (the model card: a CEILING, not the served window), the `num_ctx` parameter when the
//             modelfile sets it, and GET /api/ps -> models[].context_length for a LOADED model (the
//             window the server actually allocated: its own default when num_ctx is unset — measured
//             2026-09-13 on Ollama 0.30.5: qwen3:4b card 262144, served 32768). A loaded window beats
//             num_ctx (the server may cap or override it); until the model is loaded num_ctx stands in
//             and, absent both, the server's default window stands in when the runtime shows it (below), else only
//             the ceiling can refuse a declared row. Undeclared rows take the card last.
//             Ollama's API has no served window for an unloaded model (docs.ollama.com/faq: the default is
//             OLLAMA_CONTEXT_LENGTH, or Ollama's own pick); it shows it only through a loaded one. A loaded model whose
//             modelfile sets no num_ctx and that serves less than its card was given exactly the server default, so
//             that window, capped by each card, is what an unloaded model without num_ctx will be served.
//   LM Studio GET /api/v0/models -> data[].max_context_length (+ loaded_context_length when loaded)
//   vLLM      GET /v1/models -> data[].max_model_len
//   llama     GET /props -> default_generation_settings.n_ctx, else /v1/models -> data[].meta.n_ctx_train
//   other     GET /v1/models; absent runtime context, only an explicitly authored window is declared
package splice.upstream.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.upstream.transport.LocalHttp

private const val HTTP_OK = 200

// The wording and the schema are what a small model answers with a CALL rather than a think-out-loud
// (measured 2026-09-13 on qwen3:4b: this pair -> tool_calls in ~400 tokens; "call ping once, then say
// pong" with a bare {"type":"object"} schema -> 1024 tokens of reasoning and no call).
private const val LIVE_PROMPT = "You must call the ping tool now."

public data class LocalRuntime(val kind: LocalRuntimeKind, val version: String?)

/** A model the runtime lists; [contextLength] is its reported allocation or metadata fallback, null
 *  when unknown. [ceiling] retains an Ollama card limit independently of declaration validation. */
public data class LocalModel(
    val id: String,
    val contextLength: Long?,
    val detail: String? = null,
    val ceiling: Long? = null,
    /** What the runtime itself says about tool calling: true or false when it reports a capability list, null when
     *  it reports none. Claude Code drives every turn through tools, so a model that says false cannot serve a row. */
    val tools: Boolean? = null,
    /** What the runtime says about thinking, the same way: Ollama's `/api/show` and LM Studio's v1 listing answer it;
     *  LM Studio before 0.4 and vLLM say nothing, so null. A provider that sets `reasoning_effort = true` asks every
     *  row to think. */
    val reasoning: Boolean? = null,
    /** True when [contextLength] is not this model's own window but the Ollama server's default, read from another
     *  loaded model: the model is not loaded and its modelfile sets no num_ctx, so that default is what it will get. */
    val serverDefault: Boolean = false,
)

/** One declared row against the runtime's answer. */
public data class LocalRowVerdict(val id: String, val ok: Boolean, val reason: String)

/** doctor --live: one tiny streamed request with one tool. */
public data class LocalLiveProbe(val streams: Boolean, val toolCalls: Boolean, val detail: String)

public class LocalRuntimeProbe(baseUrl: String, private val http: LocalHttp) {
    private val json = Json { ignoreUnknownKeys = true }
    private val shapes = LocalRuntimeShapes()
    private val v1 = baseUrl.trimEnd('/')
    private val root = v1.removeSuffix("/v1")

    /** Null when nothing answers at the base URL. Detection reads the BODY, not the status: LM Studio
     *  answers 200 with an error object on every unknown path (measured 2026-09-13, llmster 0.0.24),
     *  so a 200 on /api/version proves Ollama only when it carries a version — and a list on
     *  /api/v0/models proves LM Studio only when its rows carry LM Studio's max_context_length (a
     *  server that answers every ...-/models path with the OpenAI shape is a generic one). */
    public fun detect(): LocalRuntime? {
        val ollama = get("$root/api/version")?.takeIf { it["version"] != null }
        val lmStudio = if (ollama == null) get("$root/api/v0/models")?.takeIf(shapes::lmStudioShaped) else null
        val generic = if (ollama == null && lmStudio == null) get("$v1/models") else null
        return when {
            ollama != null -> LocalRuntime(LocalRuntimeKind.OLLAMA, JsonScalars.str(ollama, "version"))
            lmStudio != null -> LocalRuntime(LocalRuntimeKind.LM_STUDIO, null)
            generic != null -> {
                val vllm = data(generic).any { it["max_model_len"] != null }
                LocalRuntime(if (vllm) LocalRuntimeKind.VLLM else LocalRuntimeKind.OPENAI_COMPATIBLE, null)
            }
            else -> null
        }
    }

    /** The runtime's model list, or null when the list call itself did not answer — a runtime still
     *  starting is not one that "lists nothing", and callers must not refuse every row for it
     *  (review 2026-09-14). [only] bounds Ollama's per-model /api/show reads to the ids the caller
     *  validates; the other listed ids come back without a window. */
    public fun models(runtime: LocalRuntime, only: Set<String>? = null): List<LocalModel>? =
        models(runtime, only, emptySet())

    /** Undeclared [inferred] rows take num_ctx before the card; declarations retain num_ctx validation. */
    public fun models(runtime: LocalRuntime, only: Set<String>?, inferred: Set<String>): List<LocalModel>? =
        when (runtime.kind) {
            LocalRuntimeKind.LM_STUDIO -> get("$root/api/v0/models")?.let { body ->
                // v0 carries the windows; v1 (LM Studio 0.4+), when it answers, says what each model can do.
                val v1 = shapes.lmStudioCapabilities(get("$root/api/v1/models"))
                data(body).map { m ->
                    // An unloaded model reports only its maximum, and LM Studio loads it with its own default window
                    // (measured: max 32768, loaded 8192), so the maximum is a ceiling, as Ollama's card is. A
                    // declared row is held to the served window once loaded; an undeclared one takes the maximum last.
                    val id = JsonScalars.strOrEmpty(m["id"])
                    val loaded = JsonScalars.long(m, "loaded_context_length")?.takeIf { it > 0 }
                    val max = JsonScalars.long(m, "max_context_length")?.takeIf { it > 0 }
                    LocalModel(
                        id,
                        loaded ?: max?.takeIf { id in inferred },
                        JsonScalars.str(m, "state"),
                        ceiling = max,
                        tools = v1[id]?.tools ?: shapes.reportsTool(m, "tool_use"),
                        reasoning = v1[id]?.reasoning,
                    )
                }
            }
            LocalRuntimeKind.OLLAMA -> get("$v1/models")?.let { body ->
                val running = ollamaRunning()
                // asked only when a row is neither loaded nor sized by num_ctx, and then once
                val serverDefault = lazy { shapes.ollamaServerDefault(running, ollamaShow) }
                data(body).map { m ->
                    ollamaModel(JsonScalars.strOrEmpty(m["id"]), running, only, inferred, serverDefault)
                }
            }
            LocalRuntimeKind.VLLM, LocalRuntimeKind.OPENAI_COMPATIBLE -> genericModels(runtime)
        }

    private fun genericModels(runtime: LocalRuntime): List<LocalModel>? = get("$v1/models")?.let { body ->
        val allocated = if (runtime.kind == LocalRuntimeKind.OPENAI_COMPATIBLE) {
            LocalPropsWindow(v1, http).read()
        } else {
            null
        }
        data(body).map { m ->
            val trained = JsonScalars.long(m["meta"] as? JsonObject, "n_ctx_train")?.takeIf { it > 0 }
            val served = JsonScalars.long(m, "max_model_len")?.takeIf { it > 0 } ?: allocated ?: trained
            LocalModel(JsonScalars.strOrEmpty(m["id"]), served)
        }
    }

    /** Refuse an unlisted row or a declaration exceeding the runtime. A null window means undeclared.
     *  An untagged id names its `:latest` tag (Ollama lists `qwen3:latest` and serves `qwen3`). A
     *  generic OpenAI-compatible server's list is not authoritative (a proxy lists aliases, llama-server
     *  lists a file path, listing may be off), so there an unlisted row is trusted, never refused
     *  (review 2026-09-14: heads that served on 0.3.x refused to boot). */
    public fun validate(
        rows: Map<String, Long?>,
        listed: List<LocalModel>,
        kind: LocalRuntimeKind = LocalRuntimeKind.OLLAMA,
        thinks: Boolean = false,
    ): List<LocalRowVerdict> = rows.map { (id, window) -> verdict(id, window, listed, kind, thinks) }

    private fun verdict(
        id: String,
        window: Long?,
        listed: List<LocalModel>,
        kind: LocalRuntimeKind,
        thinks: Boolean,
    ): LocalRowVerdict {
        val model = listed.firstOrNull { it.id == id } ?: listed.firstOrNull { it.id == "$id:latest" }
            ?: listed.singleOrNull()?.takeIf { kind == LocalRuntimeKind.OPENAI_COMPATIBLE && it.contextLength != null }
        if (model == null) {
            val ids = listed.joinToString { it.id }
            return if (kind == LocalRuntimeKind.OPENAI_COMPATIBLE) {
                LocalRowVerdict(
                    id,
                    true,
                    "not listed by the ${kind.label} server (list not authoritative; listed: $ids), $window trusted",
                )
            } else {
                LocalRowVerdict(id, false, "not listed by the runtime (listed: $ids)")
            }
        }
        val refusal = shapes.refusedCapability(model, thinks) ?: window?.let { refusal(it, model) }
        return if (refusal != null) {
            LocalRowVerdict(id, false, refusal)
        } else {
            LocalRowVerdict(id, true, acceptance(window, model))
        }
    }

    private fun refusal(window: Long, model: LocalModel): String? {
        val served = model.contextLength
        val ceiling = model.ceiling
        return when {
            served != null && window > served -> if (model.serverDefault) {
                "declares context_window $window; the model is not loaded and sets no num_ctx, so the runtime will " +
                    "serve it its default window of $served (read from a loaded model)"
            } else {
                "declares context_window $window, runtime serves $served"
            }
            served == null && ceiling != null && window > ceiling ->
                "declares context_window $window, the model allows at most $ceiling"
            else -> null
        }
    }

    /** An accepted row's line carries the runtime's own answers, its context and whether it says the model calls
     *  tools, so doctor reports both (v0.4.0 section 10). A model the runtime says cannot call tools never gets
     *  here: [verdict] refuses it. */
    private fun acceptance(window: Long?, model: LocalModel): String {
        val context = when {
            window == null -> "listed; runtime context window ${model.contextLength ?: "unknown"}"
            model.contextLength != null && model.serverDefault ->
                "listed; not loaded, the runtime's default window ${model.contextLength} >= declared $window"
            model.contextLength != null -> "listed; serves ${model.contextLength} >= declared $window"
            model.ceiling != null ->
                "listed; served window unknown until loaded (at most ${model.ceiling}), $window trusted"
            else -> "listed; the runtime reports no context length, $window trusted"
        }
        val tools = if (model.tools == true) {
            "the runtime says it calls tools"
        } else {
            "the runtime does not say whether it calls tools"
        }
        return "$context; $tools"
    }

    /** One tiny streamed request with one tool, only when the operator asked (doctor --live). */
    public fun live(model: String): LocalLiveProbe {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            put("max_tokens", LIVE_MAX_TOKENS)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", LIVE_PROMPT)
                        },
                    )
                },
            )
            put("tools", buildJsonArray { add(shapes.pingTool()) })
        }
        val reply = http("POST", "$v1/chat/completions", JsonWire.string(body))
            ?: return LocalLiveProbe(false, false, "no answer from $v1/chat/completions")
        return LocalLiveReading().read(reply)
    }

    /** `/api/ps`: the window each LOADED model was given, by name. */
    private fun ollamaRunning(): Map<String, Long> =
        (get("$root/api/ps")?.get("models") as? JsonArray)
            ?.map { it.jsonObject }
            ?.mapNotNull { m ->
                JsonScalars.long(m, "context_length")?.let { JsonScalars.strOrEmpty(m["name"]) to it }
            }
            ?.toMap()
            .orEmpty()

    private fun ollamaModel(
        id: String,
        running: Map<String, Long>,
        only: Set<String>?,
        inferred: Set<String>,
        serverDefault: Lazy<Long?>,
    ): LocalModel {
        // A bare configured id is served under :latest, including its metadata.
        val bare = id.removeSuffix(":latest")
        val spellings = setOf(id, bare)
        if (only != null && spellings.none { it in only }) return LocalModel(id, null)
        val served = (running[id] ?: running[bare] ?: running["$id:latest"])?.takeIf { it > 0 }
        return shapes.ollamaReading(id, ollamaShow.read(id), served, inferred, serverDefault)
    }

    /** Ollama's `/api/show` for one model: its card, its modelfile parameters and its capabilities. A property
     *  rather than a function so the probe stays under the function ceiling; it is read only after construction. */
    private val ollamaShow = OllamaModelCard { id ->
        http("POST", "$root/api/show", JsonWire.string(buildJsonObject { put("model", id) }))
            ?.takeIf { it.status == HTTP_OK }
            ?.let { parse(it.body) }
    }

    private fun get(url: String): JsonObject? =
        http("GET", url, null)?.takeIf { it.status == HTTP_OK }?.let { parse(it.body) }

    private fun data(obj: JsonObject?): List<JsonObject> =
        (obj?.get("data") as? JsonArray)?.map { it.jsonObject }.orEmpty()

    // Kind discrimination by shape: a runtime that is not the kind being probed answers with a body that is not a JSON object.
    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text).jsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("upstream.local_runtime_probe.parse_json", failure)
        null
    }
}

/** Ollama's `/api/show` answer for one model name, or null when it gives none. */
private fun interface OllamaModelCard {
    fun read(id: String): JsonObject?
}

/** Runtime JSON shapes, separate from the transport and declaration verdicts. */
private class LocalRuntimeShapes {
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
        // the window an unloaded model with no num_ctx will be given: the server default, capped by its card
        val unloaded = serverDefault.takeIf { served == null && numCtx == null }
            ?.value
            ?.coerceAtMost(max ?: Long.MAX_VALUE)
        // num_ctx is the best unloaded window, then the server default. Only an undeclared row falls back to the card.
        val fallback = numCtx?.takeIf { it > 0 } ?: unloaded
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

// Room for a thinking model to reason before it calls the tool: at 32 tokens qwen3:4b spent the
// whole budget inside <think> and the probe reported tool_calls=false for a model that calls tools
// fine through the head (live, 2026-09-13).
private const val LIVE_MAX_TOKENS = 1024
internal const val PING_TOOL = "ping"
