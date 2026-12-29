// NEW: V4-133/V4-387 — GET/PUT /api/heads/{head}/capture: full body capture per head,
// on by default, local disk only, size capped, keys redacted; feeds the Logs request drawer
// and the transcript view for clients with no local transcript".
//
// THE CAPTURE SWITCH IS THE TRACE KNOB, NEVER A SECOND STORE. V4-174 already built exactly this
// store (splice.head.wire.TraceStore/TurnTrace over ActivityDays, owner-only day files under
// <state>/trace/, headers redacted at write time, size-capped per record) behind
// `Knob.TRACE`/`TRACE_RETENTION_DAYS`/`TRACE_MAX_BODY_CHARS`, opt-out per head via
// `[heads.<key>.overrides] trace = false`. This route is the console's read/write surface onto those three keys
// for ONE head — it neither reads nor writes a trace file itself.
//
// THE SWITCH APPLIES TO THE NEXT REQUEST, NO RESTART (V4-444). Each head's TraceStore always exists and carries a
// TraceSwitch, seeded from the config at boot. A successful write moves that switch, the turn path reads it as each
// request arrives, and so turning capture on saves the very next request and turning it off stops the next one. A turn
// already in flight finishes the way it began. The body cap is still read when the store is built, so the answer says
// `restart_required: true` for as long as the store keeps bodies at another length than the config asks for. A write
// that changes the retention says so too. `enabled`, and a size sent back as it already was, never do.
//
// THE WRITE GOES THROUGH THE SAME TopologyWriter GET/PUT /api/topology ALREADY USES — the ONE seam
// that edits splice.toml (structure-preserving, backed up first, verified by re-parsing). This
// route only computes the three `[heads.<key>.overrides]` keys and hands the whole edited Topology
// to that writer; it holds no file handle of its own.
package splice.head.wire

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.config.Knob
import splice.core.config.KnobSource
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.json.SpliceJson
import splice.core.topology.TRACE_FOLLOW_HISTORY
import splice.core.topology.Topology
import splice.core.topology.TopologyKnobLayer
import splice.core.topology.TopologyWriteResult
import splice.core.topology.gateway.BooksKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.SafeFailureText
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.http.JsonReply
import splice.storage.config.ConfigService
import splice.topology.TopologyWriter
import splice.topology.TopologyWriterSource

internal const val CAPTURE_UNWIRED =
    "the topology writer is not wired into this control plane; /api/heads/{head}/capture cannot write it"

private const val BAD_CAPTURE_BODY =
    "the body must be {\"enabled\": bool, \"retention_days\"?: int, \"max_body_chars\"?: int}"

@Serializable
private data class CaptureWrite(
    val enabled: Boolean,
    @SerialName("retention_days") val retentionDays: Int? = null,
    @SerialName("max_body_chars") val maxBodyChars: Long? = null,
) {
    fun settings(): Map<String, String> = buildMap {
        put(Knob.TRACE.key, enabled.toString())
        retentionDays?.let { put(Knob.TRACE_RETENTION_DAYS.key, it.toString()) }
        maxBodyChars?.let { put(Knob.TRACE_MAX_BODY_CHARS.key, it.toString()) }
    }
}

/** A shared switch writes the provider default. Once there are two stores, changing one must
 *  not change the other on the next boot, even when its setting used to come from the first. */
private class CaptureEdit(
    private val current: Topology,
    private val provider: String,
    private val key: String,
    private val heads: TurnsHeadLookup,
    private val config: ConfigService,
) {
    private val direct = "$PROVIDER_LAYER_PREFIX$provider"
    private val gateway = heads.byName(direct).firstOrNull { it.key == direct }
    private val split = gateway != null && current.heads[provider]?.provider == provider
    private val table = current.providers.getValue(provider)
    private val serving = current.heads.filterValues { it.provider == provider }
    private val listener = split && key == provider

    private fun localChanges(changes: Map<String, String>): Map<String, String> {
        val command = serving[key] ?: return emptyMap()
        // Once split, a sibling's required enabled field must not replace the gateway's inherited opt-out.
        return when {
            split -> changes
            key == provider -> emptyMap()
            else -> changes.filterKeys { it in command.overrides }
        }
    }

    fun requested(changes: Map<String, String>): Topology {
        val local = localChanges(changes)
        val defaults = if (listener) preserved(direct, table.overrides, changes) else changes - local.keys
        val updated = table.copy(overrides = table.overrides + defaults)
        val commands = serving.mapValues { (name, command) ->
            val edits = when {
                name == key -> local
                listener || (split && name == provider) -> preserved(name, command.overrides, defaults)
                else -> emptyMap()
            }
            command.copy(overrides = command.overrides + edits)
        }
        return current.copy(providers = current.providers + (provider to updated), heads = current.heads + commands)
    }

    private fun preserved(name: String, own: Map<String, String>, changes: Map<String, String>): Map<String, String> {
        if (changes.isEmpty()) return emptyMap()
        val before = config.getConfig(name)
        val currentValues = buildMap {
            put(Knob.TRACE.key, before.trace.toString())
            val followsHistory = before.source(Knob.TRACE_RETENTION_DAYS) == KnobSource.DEFAULT
            val days = if (followsHistory) TRACE_FOLLOW_HISTORY else before.traceRetentionDays.toString()
            put(Knob.TRACE_RETENTION_DAYS.key, days)
            put(Knob.TRACE_MAX_BODY_CHARS.key, before.traceMaxBodyChars.toString())
        }
        return currentValues.filter { (field, value) -> field !in own && field in changes && changes[field] != value }
    }

    fun publish(requested: Topology) {
        TopologyKnobLayer(requested).publishProvider(provider, config.headLayer)
        serving.keys.forEach { name ->
            heads.byName(name).firstOrNull()?.trace?.set(config.getConfig(name).trace)
        }
        val route = gateway ?: heads.byName(BooksKeys(current).forProvider(provider)).firstOrNull()
        route?.trace?.set(config.getConfig(direct).trace)
    }
}

public class CaptureRoutes(
    private val heads: TurnsHeadLookup,
    private val config: ConfigService,
    private val topology: TopologyWriterSource,
) {
    private val json = SpliceJson.ignoreUnknown

    /** GET reports the live switch and effective retention of the named route. */
    public fun read(head: String): JsonReply {
        val found = heads.byName(head).firstOrNull() ?: return unknownHead(head)
        val cfg = config.getConfig(found.configKey)
        // The switch is what the head is doing right now; the config is only what it booted with.
        val enabled = found.trace?.on ?: cfg.trace
        val body = captureJson(enabled, cfg.traceKeptDays, false)
        return JsonReply(HttpStatusCode.OK, body)
    }

    /** PUT: writes the owning route's overrides in splice.toml through the ONE writer /api/topology
     *  uses. [retentionDays]/[maxBodyChars] left out keep whatever the head already had (env/state
     *  still win at the next boot exactly as they do for any other knob); only `enabled` is
     *  required, because a capture toggle with no state to change makes no sense. */
    public fun write(head: String, body: String): JsonReply {
        val writer = topology() ?: return refuse(HttpStatusCode.ServiceUnavailable, CAPTURE_UNWIRED)
        return synchronized(config.headLayer) { writeWith(writer, head, body) }
    }

    // Split out of write() (ReturnCount: max 3 per function) — the unwired-writer guard lives in
    // write() and everything past it lives here.
    private fun writeWith(writer: TopologyWriter, head: String, body: String): JsonReply {
        val found = heads.byName(head).firstOrNull() ?: return unknownHead(head)
        // A body that is not JSON and a body of the wrong shape get the same answer, one 400 naming the shape
        // expected, so the failure has nothing more to say.
        val parsed = decoded(body) ?: return refuse(HttpStatusCode.BadRequest, BAD_CAPTURE_BODY)
        return applyWrite(writer, found, parsed)
    }

    private fun decoded(body: String): CaptureWrite? = try {
        json.decodeFromString(CaptureWrite.serializer(), body)
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("capture_routes.parse_body", failure)
        null
    }

    private fun applyWrite(writer: TopologyWriter, found: TurnsHead, parsed: CaptureWrite): JsonReply {
        val key = found.key
        // The tree is kept beside its decoding: the write is refused when the file no longer holds it.
        val (base, current) = Cancellables.runCatchingCancellable { writer.current().let { it to decode(it) } }
            .getOrElse { failure ->
                val why = SafeFailureText.render(failure)
                return refuse(HttpStatusCode.InternalServerError, "splice.toml does not parse: $why")
            }
        val provider = current.heads[key]?.provider ?: key.removePrefix(PROVIDER_LAYER_PREFIX)
        if (provider !in current.providers) return unknownHead(key)
        val edit = CaptureEdit(current, provider, key, heads, config)
        val keptDays = config.getConfig(found.configKey).traceKeptDays
        val requested = edit.requested(parsed.settings())
        return when (val result = writer.write(requested, base)) {
            is TopologyWriteResult.Written -> {
                // Persist first; refused writes change neither held config nor capture state.
                edit.publish(requested)
                JsonReply(HttpStatusCode.OK, writtenJson(found, keptDays))
            }
            is TopologyWriteResult.Refused -> refuse(HttpStatusCode.BadRequest, refusalMessage(result))
        }
    }

    /** The answer to a write on [found], whose history was kept [keptDays] before it. */
    private fun writtenJson(found: TurnsHead, keptDays: Int): String {
        val effective = config.getConfig(found.configKey)
        val storeCap = found.trace?.maxBodyChars
        val resized = storeCap != null && storeCap != effective.traceMaxBodyChars
        return captureJson(effective.trace, effective.traceKeptDays, resized || effective.traceKeptDays != keptDays)
    }

    private fun refusalMessage(result: TopologyWriteResult.Refused): String =
        result.findings
            .joinToString("; ") { (path, text) -> "$path: $text" }
            .ifEmpty { "splice.toml write refused" }

    private fun decode(tree: JsonObject): Topology = json.decodeFromJsonElement(Topology.serializer(), tree)

    private fun unknownHead(name: String) = refuse(HttpStatusCode.BadRequest, "unknown head: $name")

    private fun captureJson(enabled: Boolean, retentionDays: Int, restartRequired: Boolean): String =
        JsonWire.string(
            buildJsonObject {
                put("enabled", enabled)
                put("retention_days", retentionDays)
                // True while the running store keeps another size than the config asks for (the file header).
                put("restart_required", restartRequired)
            },
        )

    private fun refuse(status: HttpStatusCode, message: String) =
        JsonReply(status, JsonWire.string(buildJsonObject { put("error", message) }))
}
