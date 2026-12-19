// PORT-OF: control/api/HeadResolver.kt — the heads capability owns its byte-stable status projection.
package splice.lifecycle.heads

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.GATEWAY_VERSION
import splice.core.head.GateHealth
import splice.core.head.GatePhase
import splice.core.head.Head
import splice.core.head.TurnRouteLifetime

/** Projects the current state of one runtime head using the established control API shape. */
public object HeadStatus {
    /** [pids] are the Claude Code clients running on this head now, as the caller's session registry reads them.
     *  [label] is the command a person types to reach the head, which is its own command unless the caller knows
     *  another. */
    public fun json(
        head: Head,
        authKind: String,
        dialect: String? = null,
        pids: List<Long> = emptyList(),
        label: String = head.label,
    ): JsonObject = buildJsonObject {
        val h = head.healthSnapshot()
        put("key", head.key)
        put("label", label)
        put("name", head.key)
        put("port", head.port)
        put("authKind", authKind)
        put("dialect", dialect)
        put("wantVersion", GATEWAY_VERSION)
        put("running", h.running)
        put("healthy", h.ok)
        put("hands_over", head.handsOver)
        put("last_provider_answer", providerAnswerJson(head))
        put("version", if (h.running) GATEWAY_VERSION else null as String?)
        put("versionMatch", if (h.running) true else null as Boolean?)
        put("mode", null as String?)
        val gate = h.gate
        put("gate", gateJson(gate))
        put("maxInflight", if (gate.limit <= 0) null else gate.limit)
        put("health", healthJson(head, h))
        putJsonArray("pids") { pids.forEach { add(JsonPrimitive(it)) } }
    }

    /** A route the gateway serves for a provider, as a restart reads it: its key, whether its answering turns outlive a
     *  hand-over, and its gate in the shape a head row carries. */
    public fun routeJson(route: TurnRouteLifetime): JsonObject = buildJsonObject {
        put("key", route.key)
        put("hands_over", route.handsOver)
        put("gate", gateJson(route.gate()))
    }

    /** The gate's own reading: what it holds, what it has held, and the limits that reading is judged
     *  against. Its own function because it is its own projection — the head's identity and liveness
     *  above do not change when the gate learns to report one more thing, and folding the two together
     *  made one function complex enough for the wall to stop it. */
    private fun gateJson(gate: GateHealth): JsonObject = buildJsonObject {
        put("inflight", gate.inflight)
        put("queued", gate.queued)
        if (gate.limit <= 0) put("max", "unlimited") else put("max", gate.limit)
        // V4-213: the gate's own measurements. These were literals (0 and []) while the
        // in-process gate kept no counts, so the console's in-flight list was always empty.
        put("acquired", gate.counts.acquired)
        put("released", gate.counts.released)
        put("waited", gate.counts.waited)
        put("avg_wait_ms", gate.counts.avgWaitMs)
        put("refused", gate.counts.refused)
        putJsonArray("live") {
            gate.live.forEach { slot ->
                addJsonObject {
                    put("label", slot.label)
                    put("compact", slot.compact)
                    put(
                        "phase",
                        when (slot.phase) {
                            GatePhase.CONNECT -> "connect"
                            GatePhase.STREAMING -> "streaming"
                        },
                    )
                    put("age_ms", slot.ageMs)
                    put("idle_ms", slot.idleMs)
                    slot.turnId?.let { put("turn_id", it) }
                }
            }
        }
        // The three limits a live slot's idle is read against. The two optional tiers are ABSENT
        // rather than zero or huge when the head has no limit there, because a console draws a
        // number it is given: zero would read as "no time left" and INFINITE's milliseconds as a
        // ceiling 292 million years away. Absent is the only honest spelling of "no limit here".
        put("stream_idle_ms", gate.watchdog.streamIdleMs)
        gate.watchdog.firstByteTimeoutMs?.let { put("first_byte_timeout_ms", it) }
        gate.watchdog.stallReanchorMs?.let { put("stall_reanchor_ms", it) }
    }

    private fun providerAnswerJson(head: Head): JsonElement {
        val answer = head.providerAnswer() ?: return JsonNull
        return buildJsonObject {
            put("status", answer.status)
            put("observed_at_epoch_ms", answer.observedAtEpochMs)
            put("accepted", answer.accepted)
        }
    }

    private fun healthJson(head: Head, h: splice.core.head.HeadHealth): JsonObject = buildJsonObject {
        put("localOriginErrors", h.localOriginErrors)
        put("providerErrors", h.providerErrors)
        val rates = head.rateLimitSnapshot()
        put("provider_rate_limit_turns", rates?.providerTurns)
        put("cooldown_held_turns", rates?.heldTurns)
    }
}
