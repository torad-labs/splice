// NEW: the agent's call (docs/specs/harness.md, decision 12) at one head. Before a request goes upstream, the calls
// the model made earlier in its session are put back where it made them (waiting, held, for a result owed beside the
// client's), the capabilities' tools its rule allows are offered after the client's tools, a tool a kept call was made
// of goes with it, and the request's rounds are answered through AgentRounds.
package splice.harness.threads

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.capability.Capability
import splice.core.capability.CapabilityTool
import splice.core.failure.Decline
import splice.harness.agent.AgentAsk
import splice.harness.agent.AgentSystem
import splice.harness.agent.AgentTool
import splice.harness.agent.AgentToolPort
import splice.harness.agent.AgentWire
import splice.harness.capabilities.CallFor
import splice.harness.capabilities.CapabilityRules
import splice.head.port.HarnessRequest
import splice.head.port.HarnessShape
import splice.head.port.HarnessTurn
import splice.upstream.RoundInterceptor

/** What the agent's call makes of one request. */
internal sealed class AgentEnd {
    /** The request goes as [sending] (null: as it was built), its rounds through [rounds] when it has any. */
    data class Go(val sending: JsonObject? = null, val rounds: RoundInterceptor? = null) : AgentEnd()

    /** A result owed beside the client's refused the request. */
    data class Refused(val why: Decline) : AgentEnd()
}

internal class AgentCalls(
    val head: String,
    val capabilities: List<Capability>,
    /** The tools beside the capabilities (a mode's), offered and answered through the same path. */
    private val port: AgentToolPort,
    private val records: AgentRecords,
    private val answers: AgentAnswers,
    private val besides: AgentBeside,
    private val stops: AgentStops,
) {
    private val rules = CapabilityRules()
    private val wire = AgentWire()
    private val system = AgentSystem()
    private val history = AgentHistory()

    /** The capabilities on for this head the model may call, with the tool each is offered as, the same bytes on every
     *  request. Two heads' capabilities may offer one tool name; each head answers it with its own. */
    private val agents: List<Pair<Capability, JsonObject>> =
        capabilities.filter { it.onFor(head) }.mapNotNull { capability ->
            capability.call.tool?.takeIf { capability.call.byAgent }?.let { capability to offered(it) }
        }

    /** The head stops: the work of every call stops, and none is worked until [started]. */
    fun stop() {
        stops.stop()
    }

    /** The head hands over: only tools that support new calls after retirement can start more work. */
    fun retire() {
        stops.retire()
    }

    fun started() {
        stops.started()
    }

    /** Waits, at most [withinMs], for the calls made beside the client's whose turns have ended. */
    suspend fun finish(withinMs: Long) {
        if (!besides.finish(withinMs)) stops.expire()
    }

    suspend fun around(request: HarnessRequest, turn: HarnessTurn): AgentEnd {
        val session = request.sessionId ?: return AgentEnd.Go()
        val on = CallFor(head, turn, request)
        val ported = ported(request, on)
        if (idle(session, request, ported)) return AgentEnd.Go()
        val sent = turn.sending
        val kept = when (val owed = besides.paid(session, history.matches(sent, records.of(session)), on)) {
            is Owed.Refused -> return AgentEnd.Refused(owed.why)
            is Owed.Paid -> owed.matches
        }
        val (body, carried, ports) = carrying(on, ported, kept)
        val names = carried.mapNotNull(wire::callName).toSet()
        val answering = agents.mapNotNull { (capability, tool) ->
            wire.callName(tool)?.takeIf { it in names }?.let { it to AgentTool.OfCapability(capability) }
        }.toMap() + ports.filter { it.name in names }.associateBy { it.name }
        val scoped = ports.filter { it.offered.requestScoped }.mapTo(mutableSetOf()) { it.name }
        val retained = carried.filterNot { wire.callName(it) in scoped }
        val rounds = answering.takeIf { it.isNotEmpty() }?.let {
            AgentRounds(session, it, retained, on, answers, besides, AgentAsk(body, turn))
        }
        return AgentEnd.Go(body.takeUnless { it === sent }, rounds)
    }

    /** The request splice would send for [request] were [turn] sent now, with nothing waited for: the calls its
     *  session keeps put back as its record holds them, and every tool and system text it would be offered. Null when
     *  it would go as it is. What `count_tokens` counts (decision 15). */
    suspend fun adding(request: HarnessRequest, turn: HarnessTurn): JsonObject? {
        val session = request.sessionId ?: return null
        val on = CallFor(head, turn, request)
        val ported = ported(request, on)
        if (idle(session, request, ported)) return null
        val kept = history.matches(turn.sending, records.of(session))
        return carrying(on, ported, kept).body.takeUnless { it === turn.sending }
    }

    /** The request [on]'s turn sends: [kept] put back where the model made them, the capabilities' tools its rule
     *  allows after the client's own, then the port's and the tools the kept calls were made of, and the port's
     *  texts at the end of its system text. */
    private fun carrying(on: CallFor, ported: Ported, kept: List<Match>): Carrying {
        val sent = on.turn.sending
        val clients = wire.toolNames(sent)
        val offering = agents.filter { (capability, tool) ->
            rules.offers(capability, head, on.request) && wire.callName(tool) !in clients
        }
        // The schema and handler must have the same owner. Configured capabilities reserve their names.
        val reserved = agents.mapNotNullTo(clients.toMutableSet()) { wire.callName(it.second) }
        val ports = ported.tools.filterNot { it.name in reserved }.distinctBy { it.name }
        val keptTools = kept.flatMap { it.call.tools }.filterNot { wire.callName(it) in clients }
        val carried = (offering.map { it.second } + ports.map { it.tool } + keptTools)
            .filter { tool -> on.turn.toolPolicy?.isToolAllowed(wire.callName(tool).orEmpty()) != false }
            .distinctBy(wire::callName)
        val body = system.placed(wire.withTools(history.restored(sent, kept), carried), ported.prompts)
        return Carrying(body, carried, ports)
    }

    /** A request as splice sends it: its [body], the tools it carries beyond the client's, and the port's among them. */
    private data class Carrying(val body: JsonObject, val carried: List<JsonObject>, val ports: List<AgentTool.OfPort>)

    /** Whether [request] is offered nothing and owed nothing. The calls [session] keeps go back on a request that is
     *  offered no tool too. */
    private fun idle(session: String, request: HarnessRequest, ported: Ported): Boolean {
        if (agents.isNotEmpty() || !ported.isEmpty()) return false
        return !request.shape.tools || records.of(session).isEmpty()
    }

    /** The port's tools and prompts for [request]: only a turn that carries tools is offered them, and never the
     *  requests decision 12 rules out (a worker's own session, the auto-mode review). */
    private suspend fun ported(request: HarnessRequest, on: CallFor): Ported {
        val session = on.agentSession()?.takeIf { offered(request.shape) } ?: return Ported()
        val offer = port.offer(session)
        return Ported(offer.tools.map { AgentTool.OfPort(it, port, session) }, offer.prompts)
    }

    /** Whether a request of [shape] is offered the port's tools: one that carries tools, and neither a worker's own
     *  session nor the auto-mode review. */
    private fun offered(shape: HarnessShape): Boolean = shape.tools && !shape.review && shape.workedFor == null

    /** What the port offers one request. */
    private data class Ported(
        val tools: List<AgentTool.OfPort> = emptyList(),
        val prompts: List<String> = emptyList(),
    ) {
        fun isEmpty(): Boolean = tools.isEmpty() && prompts.isEmpty()
    }

    /** The tool as the Messages API takes it: the declaration's name, description and input as its schema. */
    private fun offered(tool: CapabilityTool): JsonObject = buildJsonObject {
        put("name", tool.name)
        put("description", tool.description)
        put("input_schema", tool.input)
    }
}
