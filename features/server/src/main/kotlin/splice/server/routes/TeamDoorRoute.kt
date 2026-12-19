// NEW: gateway-no-heads. The team's door: `/door/v1/{messages, messages/count_tokens, models}` on the keyed listener,
// the same door the other callers have, with the team key in front of it. A turn is read and routed by the gateway to
// the provider its model names, an alias or an old head prefix included; this route then applies what is the server's
// to that provider, never to the selector the client wrote: the person's allowlist (a 403 naming the provider), their
// caps and budget, the ledger row, and the minimum client; and hands the turn to the provider's own serving with the
// upstream the person prefers and the id the ledger names it by, said as metadata this listener authors. No head is
// read, and none is relayed to. The `/<command>/...` routes of the heads that exist keep working beside it.
package splice.server.routes

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import splice.core.topology.ServerConfig
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.ON_BEHALF_OF_HEADER
import splice.server.caller.TurnIdentity
import splice.server.client.ClientMinimum
import splice.server.ledger.LedgerTurn
import splice.server.ledger.ROUTE_MESSAGES
import splice.server.profile.HeldPlaces
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.relay.AdmittedRelay
import splice.server.relay.ProviderBound
import splice.server.relay.ProviderCommand
import splice.server.relay.ProviderFilter
import splice.server.relay.RoutedTeamTurn
import splice.server.relay.ServedCommand
import splice.server.relay.TeamGateway
import splice.server.relay.TeamTurnMeta
import splice.server.relay.TurnAdmission
import splice.server.relay.TurnPreparation
import splice.server.relay.ordinaryPreparation
import splice.server.routing.ServerTurnPaths
import splice.share.server.HEAD_API_ROOT
import java.util.concurrent.TimeUnit

internal class TeamDoorRoute(
    private val server: ServerConfig,
    private val parts: ServerParts,
    private val minimum: ClientMinimum,
    private val admission: TurnAdmission,
    private val voice: RefusalVoice,
    private val bound: ProviderBound,
) {
    private val countPath = ServerTurnPaths.messages + "count_tokens"
    private val modelsPath = listOf(HEAD_API_ROOT, "models")

    /** `[server] keepalive_seconds` as the cadence a streamed turn's client is pinged at; none when it is 0. */
    private val keepaliveMs = server.keepaliveSeconds.takeIf { it > 0 }?.let { TimeUnit.SECONDS.toMillis(it.toLong()) }

    /** `[server] stream_idle_seconds` as the deadline on a streamed answer's silence after its first word (#791): the
     *  door's turn runs here, with no relay in front of it to time the silence, so its own watchdog keeps the deadline;
     *  none when it is 0. */
    private val streamIdleMs =
        server.streamIdleSeconds.takeIf { it > 0 }?.let { TimeUnit.SECONDS.toMillis(it.toLong()) }

    /** [rest], the path after `/door`, asked by [key]'s person. */
    suspend fun answer(call: ApplicationCall, key: ServerKey, rest: List<String>) {
        val gateway = parts.carriers.gateway ?: return voice.refuse(call, HttpStatus.NOT_FOUND, TEAM_DOOR_SHUT)
        val method = call.request.httpMethod
        when {
            ServerTurnPaths.messages(call, rest) -> turn(call, key, gateway)
            method == HttpMethod.Post && rest == countPath -> counted(call, key, gateway)
            method == HttpMethod.Get && rest == modelsPath -> listed(call, key, gateway)
            else -> voice.refuse(call, HttpStatus.NOT_FOUND, "no such path on this server's door")
        }
    }

    /** A turn: one of the person's slots, or refused before reading the body; an older laptop's is answered in the
     *  conversation, or refused with `[server.client] outdated_status`, without taking a slot (F9). */
    private suspend fun turn(call: ApplicationCall, key: ServerKey, gateway: TeamGateway) {
        val person = TurnIdentity.of(call, key).person
        val notice = minimum.told(call, person)
        if (notice != null) return upgradeNotice(call, key, gateway, notice)
        val held = admission.beforeDoor(call, key) ?: return
        try {
            val routed = gateway.routed(call, voice, counting = false, served(), mayInspect(person)) ?: return
            val provider = ProviderCommand(routed.provider, routed.names)
            val withheld = withheld(call)
            val relay = object : AdmittedRelay {
                override val preHeld: HeldPlaces = held

                override suspend fun prepare(): TurnPreparation? =
                    if (refusesPending(call, routed)) null else ordinaryPreparation

                override suspend fun relay(turn: LedgerTurn) {
                    val preferred = parts.people.of(person).preferred
                    val named = parts.books.turns.named(turn).second
                    val said = TeamTurnMeta(preferred, named, keepaliveMs = keepaliveMs, withheldHeaders = withheld)
                    routed.serve(said.copy(streamIdleMs = streamIdleMs))
                }
            }
            admission.served(call, key, provider, ROUTE_MESSAGES, relay)
        } finally {
            held.release()
        }
    }

    private suspend fun upgradeNotice(call: ApplicationCall, key: ServerKey, gateway: TeamGateway, notice: String) {
        val person = TurnIdentity.of(call, key).person
        val routed = gateway.routed(call, voice, counting = false, served(), mayInspect(person)) ?: return
        val provider = ProviderCommand(routed.provider, routed.names)
        if (!refusesUpgrade(call, key, provider, notice)) {
            routed.serve(TeamTurnMeta(notice = notice, withheldHeaders = withheld(call)))
        }
    }

    private suspend fun refusesUpgrade(
        call: ApplicationCall,
        key: ServerKey,
        command: ServedCommand,
        notice: String,
    ): Boolean {
        val denied = if (key.service == null) false else admission.refusesAccess(call, key, command)
        return denied || admission.refusesNotice(call, key, command) || minimum.refused(call, voice, notice)
    }

    private fun withheld(call: ApplicationCall): Set<String> = bound.withheld(call) + ON_BEHALF_OF_HEADER

    /** A token count: no slot, but the person's allowlist holds as it does for a turn. */
    private suspend fun counted(call: ApplicationCall, key: ServerKey, gateway: TeamGateway) {
        val routed = gateway.routed(call, voice, counting = true, served(), mayInspect(key.person)) ?: return
        val refusal = parts.limits.access.refusal(key.person, ProviderCommand(routed.provider, routed.names))
        if (refusal != null) return voice.refuse(call, HttpStatus.FORBIDDEN, refusal)
        if (!refusesPending(call, routed)) routed.serve(TeamTurnMeta(withheldHeaders = withheld(call)))
    }

    private suspend fun refusesPending(call: ApplicationCall, routed: RoutedTeamTurn): Boolean {
        val unavailable = routed.modelUnavailable ?: return false
        voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, unavailable)
        return true
    }

    private fun mayInspect(person: String): ProviderFilter = ProviderFilter { provider, names ->
        parts.limits.access.refusal(person, ProviderCommand(provider, names)) == null
    }

    /** The models the person may pick: those of the providers this server serves and their allowlist lets them use. */
    private suspend fun listed(call: ApplicationCall, key: ServerKey, gateway: TeamGateway) {
        val served = served()
        gateway.models(call, voice) { provider, names ->
            served(provider, names) &&
                parts.limits.access.refusal(key.person, ProviderCommand(provider, names)) == null
        }
    }

    /** The providers this server serves: those `[server] commands` names, by key or by a head that runs one. */
    private fun served(): ProviderFilter = ProviderFilter { _, names -> names.any { it in server.commands } }
}

private const val TEAM_DOOR_SHUT = "this server's door is not open: no provider is up to serve it"
