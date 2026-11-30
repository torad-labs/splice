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
// already in flight finishes the way it began. The retention and body-cap keys are still read when the store is built,
// so changing THEM reports `restart_required: true`; `enabled` alone never does.
//
// THE WRITE GOES THROUGH THE SAME TopologyWriter GET/PUT /api/topology ALREADY USES — the ONE seam
// that edits splice.toml (structure-preserving, backed up first, verified by re-parsing). This
// route only computes the three `[heads.<key>.overrides]` keys and hands the whole edited Topology
// to that writer; it holds no file handle of its own.
package splice.head.wire

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.config.ConfigService
import splice.core.config.Knob
import splice.core.topology.Topology
import splice.core.topology.TopologyWriteResult
import splice.core.topology.TopologyWriter
import splice.core.topology.TopologyWriterSource
import splice.core.topology.gateway.BooksKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.SafeFailureText
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.http.JsonReply

internal const val CAPTURE_UNWIRED =
    "the topology writer is not wired into this control plane; /api/heads/{head}/capture cannot write it"

private const val BAD_CAPTURE_BODY =
    "the body must be {\"enabled\": bool, \"retention_days\"?: int, \"max_body_chars\"?: int}"

@Serializable
private data class CaptureWrite(
    val enabled: Boolean,
    @SerialName("retention_days") val retentionDays: Int? = null,
    @SerialName("max_body_chars") val maxBodyChars: Long? = null,
)

public class CaptureRoutes(
    private val heads: TurnsHeadLookup,
    private val config: ConfigService,
    private val topology: TopologyWriterSource,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** GET: the head's EFFECTIVE trace settings, in the layering GET /api/config reports: `trace` from
     *  that head's overrides only (a head-only knob), retention from every layer
     *  (env/state/PATCH included) — what the daemon is actually doing right now. A provider the gateway serves reads
     *  its own layer, `providers.<name>`, so that is the one reported for it. */
    public fun read(head: String): JsonReply {
        val found = heads.byName(head).firstOrNull() ?: return unknownHead(head)
        val cfg = config.getConfig(found.configKey)
        // The switch is what the head is doing right now; the config is only what it booted with.
        val enabled = found.trace?.on ?: cfg.trace
        val body = captureJson(enabled, cfg.traceKeptDays, false)
        return JsonReply(HttpStatusCode.OK, body)
    }

    /** PUT: writes `[heads.<key>.overrides]` on splice.toml through the ONE writer /api/topology
     *  uses. [retentionDays]/[maxBodyChars] left out keep whatever the head already had (env/state
     *  still win at the next boot exactly as they do for any other knob); only `enabled` is
     *  required, because a capture toggle with no state to change makes no sense. */
    public fun write(head: String, body: String): JsonReply {
        val writer = topology() ?: return refuse(HttpStatusCode.ServiceUnavailable, CAPTURE_UNWIRED)
        return writeWith(writer, head, body)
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
        // Every turn is recorded by its PROVIDER's store, under the provider's books key, so the switch is the provider's
        // and its opt-out lives in [providers.<p>.overrides]: a head's own table is never read by the turn path.
        val provider = providerOf(current, key) ?: return unknownHead(key)
        val table = current.providers.getValue(provider)
        val overrides = table.overrides.toMutableMap()
        // Absence now inherits the on-by-default policy; Off must persist an explicit false.
        overrides[Knob.TRACE.key] = parsed.enabled.toString()
        parsed.retentionDays?.let { overrides[Knob.TRACE_RETENTION_DAYS.key] = it.toString() }
        parsed.maxBodyChars?.let { overrides[Knob.TRACE_MAX_BODY_CHARS.key] = it.toString() }
        val requested = current.copy(providers = current.providers + (provider to table.copy(overrides = overrides)))
        return when (val result = writer.write(requested, base)) {
            is TopologyWriteResult.Written -> {
                // Persist first; refused writes change neither held config nor capture state.
                val serving = current.heads.filterValues { it.provider == provider }.keys
                config.headLayer.setProvider(provider, serving, overrides)
                // The switch the turn path reads is the provider's books', not the head's own.
                val route = heads.byName(BooksKeys(current).forProvider(provider)).firstOrNull() ?: found
                route.trace?.set(parsed.enabled)
                // GET by a head's own name reads the head's switch: keep it telling the same truth.
                found.trace?.set(parsed.enabled)
                JsonReply(HttpStatusCode.OK, writtenJson(key, parsed))
            }
            is TopologyWriteResult.Refused -> refuse(HttpStatusCode.BadRequest, refusalMessage(result))
        }
    }

    /** The provider [key] names: a head's provider, else the provider's own key, else a provider whose books moved off the
     *  name of a head that serves another (`providers.<name>`, BooksKeys). Null when it names none in the file. */
    private fun providerOf(topology: Topology, key: String): String? =
        (topology.heads[key]?.provider ?: key.removePrefix("providers.")).takeIf { it in topology.providers }

    private fun writtenJson(key: String, parsed: CaptureWrite): String {
        val effective = config.getConfig(key)
        val retentionDays = parsed.retentionDays ?: effective.traceKeptDays
        val sizing = parsed.retentionDays != null || parsed.maxBodyChars != null
        return captureJson(parsed.enabled, retentionDays, sizing)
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
                // True only when this write changed a size the store reads at construction (the file header).
                put("restart_required", restartRequired)
            },
        )

    private fun refuse(status: HttpStatusCode, message: String) =
        JsonReply(status, JsonWire.string(buildJsonObject { put("error", message) }))
}
