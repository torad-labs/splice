// NEW: gateway-no-heads. The door as a keyed team reaches it through the team listener (features/server, TeamDoorRoute):
// the same lineup, routing and serving as the other callers have, with no head. The listener admits the person by their
// key and applies their allowlist, caps, ledger and minimum client to the provider this resolves the selector to, aliases
// and old head prefixes included; this reads the request, finds that provider, and serves the turn on the provider's own
// serving with the metadata the listener authored, never trusting a header of the caller's. A turn's row reads as the
// terminal's: it is a `claude` session of this machine's door, wherever it was typed.
package splice.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.core.topology.Topology
import splice.core.turn.TERMINAL_DOOR
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.desktop.catalog.DOOR_MODEL_WAITING
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.DoorCatalog
import splice.head.GatewayIntent
import splice.head.GatewayRead
import splice.head.GatewayTurn
import splice.head.ListenerSays
import splice.http.JsonReply
import splice.http.RefusalVoice
import splice.server.relay.ProviderFilter
import splice.server.relay.RoutedTeamTurn
import splice.server.relay.TeamGateway
import splice.server.relay.TeamTurnMeta

public class TeamDoor : TeamGateway {
    private val body = DoorBody()
    private val routing = DoorRouting()

    @Volatile
    private var opened: Opened? = null

    /** The providers a team is served, and the names an operator may call each by (TeamNames): `[server] commands` and
     *  a person's allowlist still name a head by its command or key, and now a provider by its key. */
    public fun open(providers: DesktopProviders, topology: Topology) {
        val names = TeamNames(topology)
        opened = Opened(providers, topology.providers.keys.associateWith(names::of))
    }

    override suspend fun routed(
        call: ApplicationCall,
        voice: RefusalVoice,
        counting: Boolean,
        serves: ProviderFilter,
        mayInspectPending: ProviderFilter,
        person: String,
    ): RoutedTeamTurn? {
        val open = opened ?: return refused(call, voice, HttpStatus.SERVICE_UNAVAILABLE, STARTING)
        val scope = TurnProviders(serves, mayInspectPending, RouteOwner.Member(person))
        return routedOn(open, call, voice, counting, scope)
    }

    private suspend fun routedOn(
        open: Opened,
        call: ApplicationCall,
        voice: RefusalVoice,
        counting: Boolean,
        scope: TurnProviders,
    ): RoutedTeamTurn? {
        val lineup = open.providers.lineup().serving { open.allows(it, scope.serves) }
        val request = body.read(call, voice, lineup.providers, NO_PROVIDER) ?: return null
        val model = JsonScalars.str(request, REQUEST_MODEL).orEmpty()
        val intent = GatewayIntent(call.request.headers, request, counting)
        val ask = DoorAsk(
            request,
            model,
            intent.session,
            autoModeReview = intent.review,
            subagent = intent.child,
        )
        val served = routing.of(lineup, ask, default = null, named = true, caller = scope.owner)
        val route = served ?: open.providers.waiting(lineup, model) { open.allows(it, scope.mayInspectPending) }
            ?.let { (provider, id) -> DoorRoute(provider, id) }
            ?: return refused(call, voice, HttpStatus.BAD_REQUEST, "model \"$model\" is not served here")
        val unavailable = DOOR_MODEL_WAITING.takeIf { served == null }
        return Routed(call, route, ask, intent, scope.owner, counting, open.namesOf(route.provider.key), unavailable)
    }

    override suspend fun models(call: ApplicationCall, voice: RefusalVoice, serves: ProviderFilter) {
        val open = opened ?: return voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, STARTING)
        val lineup = open.providers.lineup().serving { open.allows(it, serves) }
        // A team's clients are Claude Code in a terminal, whose 1M variant holds Claude Code's own million; `[desktop]`
        // states Claude Desktop's Code-tab windows and does not reach this list.
        JsonReply(HttpStatusCode.OK, DoorCatalog(lineup).discovery().toString()).send(call)
    }

    override suspend fun providerModels(serves: ProviderFilter): List<JsonObject>? {
        val open = opened ?: return null
        return DoorCatalog(open.providers.lineup().serving { open.allows(it, serves) }).forwarded
    }

    private suspend fun refused(call: ApplicationCall, voice: RefusalVoice, status: Int, why: String): Nothing? {
        voice.refuse(call, status, why)
        return null
    }

    private data class TurnProviders(
        val serves: ProviderFilter,
        val mayInspectPending: ProviderFilter,
        val owner: RouteOwner.Member,
    )

    private class Opened(val providers: DesktopProviders, private val names: Map<String, Set<String>>) {
        fun namesOf(provider: String): Set<String> = names[provider].orEmpty()

        fun allows(provider: DoorProvider, serves: ProviderFilter): Boolean =
            serves(provider.key, namesOf(provider.key))
    }

    /** A turn read and routed, served once the listener has admitted it. */
    private inner class Routed(
        private val call: ApplicationCall,
        private val route: DoorRoute,
        private val ask: DoorAsk,
        private val intent: GatewayIntent,
        private val owner: RouteOwner.Member,
        private val counting: Boolean,
        override val names: Set<String>,
        override val modelUnavailable: String?,
    ) : RoutedTeamTurn {
        override val provider: String = route.provider.key

        override suspend fun serve(meta: TeamTurnMeta) {
            val request = ask.asking(route.upstream)
            val turn = GatewayTurn(
                JsonWire.bytes(request),
                TERMINAL_DOOR,
                null,
                listener = ListenerSays(
                    meta.preferredUpstream,
                    meta.servedTurn,
                    meta.notice,
                    meta.keepaliveMs,
                    meta.streamIdleMs,
                ),
                withheldHeaders = meta.withheldHeaders,
                read = GatewayRead(route.askedModel(ask), request = request, intent = intent),
            )
            if (counting) return route.provider.countTokens(call, turn)
            if (intent.main && meta.notice == null) routing.remember(owner, ask, route)
            route.provider.serve(call, turn)
        }
    }
}

private const val NO_PROVIDER = "no provider is served on this server's door"
private const val STARTING = "this server's door opens once its providers are up"
