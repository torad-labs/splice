// NEW: PATCH /api/config?head=<key> — the per-command half of the config write. The global PATCH changes a
// value for every command; this one sets, changes or clears the value one command runs with.
//
// WHERE A VALUE LANDS (gateway-no-heads, HeadOverrideLanding). A knob a turn is served by (maxInflight, the retry and
// reasoning knobs) is the provider's: it is written to `[providers.<key>.overrides]`, where the gateway and every
// command on that provider read it, and the reply names the provider and those commands. A value only a head held would
// be a boot finding (GatewayMoveChecks, since cb8e877ae on Nov 21, 2026), which is what this write was refused with
// until it was sent here later that day. A display or trace knob is the command's own and stays in
// `[heads.<key>.overrides]`.
//
// IT IS NOT A SECOND WRITE PATH. The edit goes through the one TopologyWriter that PUT /api/topology and the
// capture switch use: structure-preserving (the operator's comments and ordering stay), backed up first,
// verified by re-parsing, and refused with findings when the daemon would ignore a value at boot (the same
// coercion ConfigService applies to the global layers). A refusal writes nothing.
//
// A WRITE THAT LANDED ACTS NOW WHERE THE KNOB IS LIVE. The daemon's held per-command layer follows the file
// ([ConfigService.headLayer]), so a knob read through the head's config on each request takes the new
// value on the next request. A knob the daemon reads once at start is named in `restart_required`, and the
// response says so instead of claiming it is live. Clearing an override (null) removes the line and the
// command falls back to the global value, which `effective` shows.
//
// A KNOB ONLY THE DAEMON-WIDE VALUE REACHES IS REFUSED (Oct 12, §9 audit): every reader of a daemonWideKnobs entry asks
// the global view, so a command's own value would be written, answered live and never read. Clearing one is allowed.
package splice.configuration.knobs

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.config.ConfigService
import splice.core.config.Knob
import splice.core.config.KnobScope
import splice.core.config.knobsByKey
import splice.core.config.restartRequiredKnobKeys
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyKnobLayer
import splice.core.topology.TopologyWriteResult
import splice.core.topology.TopologyWriter
import splice.core.topology.TopologyWriterSource
import splice.core.util.Cancellables
import splice.core.util.JsonWire
import splice.core.util.SafeFailureText
import splice.http.JsonReply

private const val NOT_SCALAR = "invalid value (must be a scalar or null)"

// why: the words a per-command write of a daemon-wide knob is refused with, naming where the value is set instead.
private const val DAEMON_WIDE =
    "splice reads this setting once for every command, never per command; set it for every command (PATCH /api/config)"

// why: mirrorReasoning is read per command, but ConfigCoercion pins it false on every layer, so a value is ignored.
private const val MIRROR_PINNED_FALSE = "pinned false by project rule on every command; not configurable"

private const val PROVIDER_BOUND =
    "set this bound under [providers.<key>.overrides] or for every command (PATCH /api/config)"
private const val HEAD_WRITE_UNWIRED =
    "the topology writer is not wired into this control plane; a command's value cannot be written"

internal class HeadOverrideWrite(
    private val config: ConfigService,
    private val topology: TopologyWriterSource,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** What the request asks of one command: the values to set (null clears) and the keys refused before any write. */
    private data class Ask(val wanted: Map<String, String?>, val rejected: Map<String, String>)

    /** [partial] is knob key to the value to set, or JSON null to clear the command's own value. */
    fun write(head: String, partial: JsonObject): JsonReply {
        val writer = topology() ?: return refuse(HttpStatusCode.ServiceUnavailable, HEAD_WRITE_UNWIRED)
        return synchronized(config.headLayer) { writeWith(writer, head, partial) }
    }

    private fun writeWith(writer: TopologyWriter, head: String, partial: JsonObject): JsonReply {
        // The tree is kept beside its decoding: the write is refused when the file no longer holds it.
        val (base, current) = Cancellables.runCatchingCancellable { writer.current().let { it to decode(it) } }
            .getOrElse { failure ->
                val why = SafeFailureText.render(failure)
                return refuse(HttpStatusCode.InternalServerError, "splice.toml does not parse: $why")
            }
        if (head !in current.heads) return refuse(HttpStatusCode.BadRequest, "unknown head: $head")
        val ask = ask(partial, head, LegacyKnobScope(current))
        return if (ask.rejected.isNotEmpty()) {
            refused(emptyList(), ask.rejected, emptyList())
        } else {
            land(writer, base, current, head, ask)
        }
    }

    private fun ask(partial: JsonObject, head: String, legacy: LegacyKnobScope): Ask {
        val rejected = LinkedHashMap<String, String>()
        val wanted = LinkedHashMap<String, String?>()
        for ((key, value) in partial) {
            val knob = knobsByKey[key]
            val refusal = knob?.let { refusal(it, head, legacy) }
            when {
                knob == null -> rejected[key] = "unknown key"
                refusal != null && value !is JsonNull -> rejected[key] = refusal
                value !is JsonPrimitive -> rejected[key] = NOT_SCALAR
                else -> wanted[key] = value.takeUnless { it is JsonNull }?.content
            }
        }
        return Ask(wanted, rejected)
    }

    private fun refusal(knob: Knob, head: String, legacy: LegacyKnobScope): String? = when {
        knob.pinned -> MIRROR_PINNED_FALSE
        knob.scope == KnobScope.PROVIDER_BOUND -> PROVIDER_BOUND
        knob.commandTarget == null -> DAEMON_WIDE
        else -> legacy.refusal(head, knob)
    }

    private fun land(writer: TopologyWriter, base: JsonObject, current: Topology, head: String, ask: Ask): JsonReply {
        val to = HeadOverrideLanding(current, head, ask.wanted)
        return when (val result = writer.write(to.requested, base)) {
            is TopologyWriteResult.Refused -> refused(to.tables, ask.rejected, result.findings)
            is TopologyWriteResult.Written -> {
                TopologyKnobLayer(to.requested).publishProvider(to.provider, config.headLayer)
                JsonReply(HttpStatusCode.OK, writtenJson(ask, to))
            }
        }
    }

    private fun writtenJson(ask: Ask, to: HeadOverrideLanding): String {
        val restart = ask.wanted.keys.filter { it in restartRequiredKnobKeys }
        return JsonWire.string(
            buildJsonObject {
                putJsonObject("applied") { ask.wanted.forEach { (key, value) -> put(key, value) } }
                putJsonObject("rejected") { ask.rejected.forEach { (key, why) -> put(key, why) } }
                putJsonArray("restart_required") { restart.forEach { add(it) } }
                // The knobs of this write its provider holds, and every command that reads them from there.
                putJsonObject("provider") {
                    put("key", to.provider)
                    putJsonArray("knobs") { to.carried.forEach { add(it) } }
                    putJsonArray("commands") { to.sharing.forEach { add(it) } }
                }
                put("persisted", "splice.toml")
            },
        )
    }

    /** A finding names `heads.<head>.overrides.<key>` or `providers.<key>.overrides.<key>` ([tables]); that key is
     *  the one rejected, with the daemon's own reason. */
    private fun refused(
        tables: List<String>,
        rejected: Map<String, String>,
        findings: List<TopologyFinding>,
    ): JsonReply {
        val byKey = findings.mapNotNull { finding ->
            tables.firstOrNull { finding.path.startsWith(it) }?.let { finding.path.removePrefix(it) to finding.message }
        }.toMap()
        val message = findings.joinToString("; ") { it.text() }.ifEmpty { "splice.toml write refused" }
        val body = buildJsonObject {
            put("error", message)
            putJsonObject("rejected") { (rejected + byKey).forEach { (key, why) -> put(key, why) } }
            putJsonObject("applied") {}
            put("persisted", null as String?)
        }
        return JsonReply(HttpStatusCode.BadRequest, JsonWire.string(body))
    }

    private fun decode(tree: JsonObject): Topology = json.decodeFromJsonElement(Topology.serializer(), tree)

    private fun refuse(status: HttpStatusCode, message: String) =
        JsonReply(status, JsonWire.string(buildJsonObject { put("error", message) }))
}
