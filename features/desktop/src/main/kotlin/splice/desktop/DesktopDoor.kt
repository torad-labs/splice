// NEW: desktop-door (docs/specs/desktop-door.md, decisions 1, 2, 5 and 7). A turn of Claude Code in Mantle mode,
// answered under /door on the control port, which a restart does not move (and under /desktop, its path before the
// door had two callers, for a Desktop set up then).
//
// door-default (docs/specs/door-default.md, decision 3): the door admits two callers, Claude Desktop's Code tab and the
// terminal's `claude`, each by its own key (DoorCaller), and no other key opens it. While a caller's switch is off the
// door refuses its turns, saying how to open it, and nothing is sent upstream. The model a request names picks the head
// (DoorRouting); a model the door does not serve is refused here, in Anthropic's shape, and nothing is sent upstream. A
// turn with a route goes to its head as the model that head runs it as (DoorRelay). For the terminal's `claude`, a
// model of Anthropic's that a request names runs where a head serves it, or is refused by name (DoorRouting).
package splice.desktop

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.client.desktop.GatewayDiscovery
import splice.core.client.LAUNCH_PROVIDER_HEADER
import splice.core.config.UserHome
import splice.core.topology.desktop.DesktopConfig
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.core.weights.REQUESTED_MODEL_HEADER
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import splice.core.wire.HttpStatus
import splice.desktop.catalog.DOOR_MODEL_WAITING
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.ModelDiscovery
import splice.desktop.record.CONFIG_REVISION_HEADER
import splice.desktop.steer.HelperGateway
import splice.head.GatewayIntent
import splice.http.JsonReply
import splice.http.RefusalVoice
import splice.launch.install.GEMINI_CODE_HELP
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.storage.speed.SessionSpeeds

public class DesktopDoor(
    private val callers: List<DoorCaller>,
    private val providers: DesktopProviders,
    clock: WallClock = WallClock(System::currentTimeMillis),
    sessionSpeeds: SessionSpeeds? = null,
    /** splice.toml's `[desktop]`: the Code-tab windows app-mode counts are scaled to and the catalog's 1M bar. */
    private val desktop: DesktopConfig = DesktopConfig(),
    private val helpers: HelperGateway? = null,
) {
    /** The door's own voice, for a key it holds for no caller: it can't tell whose session that is, so its words name
     *  splice alone and say where each caller's key comes from. */
    private val voice = RefusalVoice("")
    private val body = DoorBody()
    private val routing = DoorRouting()
    private val toProvider = DoorRelay(clock, sessionSpeeds)
    private val windows = DoorAppWindows(desktop)
    private val others = DoorOtherModels(desktop)
    private val discovery = GatewayDiscovery()
    private val gatewayModels = GatewayModels()
    private val projects = DoorProjects(UserHome.dir())
    private val overResponses = ResponsesDoor(providers, desktop)
    private val openAiKeys = GatewayKeys()
    private val overChat = ChatCompletionsDoor(providers, clock) { call, caller, request ->
        turn(call, caller, DoorRequest(providers.lineup(), request), counting = false)
    }

    /** `POST /door/v1/messages`, with or without `?beta=true`. */
    public suspend fun messages(call: ApplicationCall): Unit = answer(call, counting = false)

    /** `POST /door/v1/messages/count_tokens`, with or without `?beta=true`. */
    public suspend fun countTokens(call: ApplicationCall): Unit = answer(call, counting = true)

    /** `GET /door/v1/models` (`limit`, `after_id`): the door's models as its caller reads them. Claude Desktop's
     *  gateway discovery takes the catalog's Desktop list (DoorCatalog); the terminal's `claude`, in Claude Code's
     *  gateway mode, takes the Splice gateway's one list (head-catalog, GatewayModels), read at each request. */
    public suspend fun models(call: ApplicationCall) {
        // Codex says which list it reads by how it asks (ResponsesDoor): its own shape, refused in the shape it reads.
        if (call.request.queryParameters[CODEX_CLIENT_VERSION] != null) return overResponses.models(call, keyed(call))
        val caller = admitted(call) ?: return
        val lineup = providers.lineup()
        val catalog = DoorCatalog(lineup, desktop)
        val default = caller.default(lineup)
        if (caller is DesktopCaller) {
            caller.discovered(catalog.desktopRead(default), call.request.headers[CONFIG_REVISION_HEADER])
            JsonReply(HttpStatusCode.OK, catalog.discovery(default, ModelDiscovery.DESKTOP).toString()).send(call)
            return
        }
        listed(call, lineup)
    }

    /** `GET /gateway/v1/models`: the gateway's list for whoever asks. Codex says which list it reads by how it asks
     *  and Claude's clients by the version header every request of theirs carries ([models]); any other client is
     *  one of OpenAI's APIs, admitted and refused as those are (GatewayKeys) and given the gateway's one list, whose
     *  page an OpenAI client reads as its own. */
    public suspend fun gatewayModels(call: ApplicationCall) {
        val codex = call.request.queryParameters[CODEX_CLIENT_VERSION] != null
        if (codex || ANTHROPIC_VERSION_HEADER in call.request.headers) return models(call)
        openAiKeys.admitted(call, keyed(call)) ?: return
        listed(call, providers.lineup())
    }

    /** One page of the gateway's one list ([lineup]'s), as [call]'s `limit` and `after_id` ask. */
    private suspend fun listed(call: ApplicationCall, lineup: DesktopLineup) {
        val query = call.request.queryParameters
        val page = discovery.page(
            gatewayModels.of(lineup),
            query[LIMIT_PARAM]?.toIntOrNull(),
            query[AFTER_ID],
        )
        JsonReply(HttpStatusCode.OK, page.toString()).send(call)
    }

    /** `POST /gateway/v1/chat/completions`: an OpenAI Chat Completions request, answered by the turn every caller
     *  of the gateway gets and said back in Chat Completions (ChatCompletionsDoor). */
    public suspend fun chatCompletions(call: ApplicationCall): Unit = overChat.answer(call, keyed(call))

    /** `POST /gateway/v1/responses`: an OpenAI Responses request, sent on as it came to the provider of the model it
     *  names (ResponsesDoor). */
    public suspend fun responses(call: ApplicationCall): Unit = overResponses.relay(call, keyed(call))

    /** [call] answered for the caller whose key it presents; refused in Anthropic's shape, with nothing sent upstream,
     *  when it presents none, a wrong one or one that was replaced. */
    private suspend fun answer(call: ApplicationCall, counting: Boolean) {
        val caller = admitted(call) ?: return
        routed(call, caller, counting)
    }

    /** The caller whose key [call] presents; null when it presents none the door knows. A gateway client sends its
     *  key as `x-api-key` unless told bearer, as Claude Desktop's own process does (desktop-full, df-wire-door).
     *  Authorization decides when both are there. */
    private fun keyed(call: ApplicationCall): DoorCaller? {
        val headers = call.request.headers
        val presented = headers[HttpHeaders.Authorization] ?: headers[DOOR_API_KEY_HEADER]?.let { "Bearer $it" }
        return callers.firstOrNull { it.presents(presented) }
    }

    /** [call], from [caller], read and sent to the provider the model it names picks. */
    private suspend fun routed(call: ApplicationCall, caller: DoorCaller, counting: Boolean) {
        val lineup = providers.lineup()
        val request = read(call, caller, lineup) ?: return
        turn(call, caller, DoorRequest(lineup, request), counting)
    }

    /** [asked], a request [caller] made on [call], sent to the provider the model it names picks: the way every
     *  turn of the door takes, whichever API its client spoke it in. */
    private suspend fun turn(call: ApplicationCall, caller: DoorCaller, asked: DoorRequest, counting: Boolean) {
        val seen = asked.lineup
        val request = asked.request
        val model = JsonScalars.str(request, REQUEST_MODEL).orEmpty()
        val headers = call.request.headers
        val intent = GatewayIntent(headers, request, counting)
        val ask = DoorAsk(
            request,
            model,
            intent.session,
            appMode = windows.app(headers),
            appRevision = headers[CONFIG_REVISION_HEADER],
            autoModeReview = intent.review,
            launched = headers[LAUNCH_PROVIDER_HEADER],
            subagent = intent.child,
        )
        caller.asked(ask)
        val (lineup, found) = placed(seen, caller, ask)
        val route = found
            ?: desktopOnlyRoute(call, caller, lineup, ask)
            ?: return
        val cli = if (intent.main) projects.session(headers, ask) else null
        if (helperStep(call, caller, ask, cli)) return
        val project = cli?.let { projects.witness(call, caller, it) }
        val admission = DoorAdmission(caller.window(lineup), project, others.of(caller, lineup, route))
        val resolved = windows.resolve(headers, ask, lineup, route).copy(admission = admission)
        if (intent.main) routing.remember(caller.owner, ask, route)
        toProvider.send(call, caller, route, resolved, counting, intent)
    }

    private fun routed(lineup: DesktopLineup, caller: DoorCaller, ask: DoorAsk): DoorRoute? =
        routing.of(lineup, ask, caller.default(lineup), caller.runsNamedModels, caller.owner)

    /** Where [ask] runs and the door it was found on: [seen], or the one the joined gateways' newer lists make. */
    private suspend fun placed(seen: DesktopLineup, caller: DoorCaller, ask: DoorAsk): Pair<DesktopLineup, DoorRoute?> {
        routed(seen, caller, ask)?.let { return seen to it }
        val lineup = afterMiss(seen, ask)
        return lineup to routed(lineup, caller, ask)
    }

    /** The door once the gateways this machine joined were asked again for the models they list, since [ask] names one
     *  no list here holds; [seen] when that brought nothing new. */
    private suspend fun afterMiss(seen: DesktopLineup, ask: DoorAsk): DesktopLineup {
        if (seen.findDesktopOnly(ask.model) != null) return seen
        return providers.afterMiss(seen) ?: seen
    }

    private suspend fun helperStep(call: ApplicationCall, caller: DoorCaller, ask: DoorAsk, cli: String?): Boolean {
        // A helper's step is splice's own answer, so a turn that names its weights goes on to its provider.
        if (REQUESTED_MODEL_HEADER in call.request.headers) return false
        if (cli == null || caller !is DesktopCaller) return false
        return helpers?.answer(call, ask, cli) == true
    }

    /** Desktop project Chat also uses Claude Code headers and tools. The Desktop key identifies the caller. */
    private suspend fun desktopOnlyRoute(
        call: ApplicationCall,
        caller: DoorCaller,
        lineup: DesktopLineup,
        ask: DoorAsk,
    ): DoorRoute? {
        val desktopHit = lineup.findDesktopOnly(ask.model)
        if (desktopHit == null) {
            val off = lineup.offReason(ask.model) ?: lineup.offReason(caller.default(lineup))
            if (off != null) {
                caller.voice.refuse(call, HttpStatus.BAD_REQUEST, "model not served: $off")
            } else if (providers.waiting(lineup, ask.model) != null) {
                caller.voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, DOOR_MODEL_WAITING)
            } else {
                val why = lineup.awayReason(ask.model) ?: "model \"${ask.model}\" ${caller.notInDoor}"
                caller.voice.refuse(call, HttpStatus.BAD_REQUEST, why)
            }
            return null
        }
        if (caller !is DesktopCaller) {
            caller.voice.refuse(call, HttpStatus.BAD_REQUEST, "model \"${ask.model}\" requires Claude Desktop")
            return null
        }
        // Native/auto Code and a model switch in an unwrapped client bypass desktop-launch.
        // Only the explicit Code entrypoint rules out ACP; project chats use the same CLI and tools.
        val agent = call.request.headers[HttpHeaders.UserAgent].orEmpty()
        if (desktopHit.first.key == ANTIGRAVITY_KEY && CODE_CLIENT.containsMatchIn(agent)) {
            caller.voice.refuse(call, HttpStatus.BAD_REQUEST, GEMINI_CODE_HELP)
            return null
        }
        return DoorRoute(
            desktopHit.first,
            desktopHit.second.upstream,
            lineup.canonicalOf(desktopHit.first, desktopHit.second.upstream),
        )
    }

    /** The caller whose key [call] presents, while its switch is on; null once [call] has been refused
     *  ([DOOR_REFUSAL_STATUS]): with no key it knows, or saying how to open a caller's door that is shut. */
    private suspend fun admitted(call: ApplicationCall): DoorCaller? {
        val caller = keyed(call)
        if (caller == null) {
            voice.refuse(call, DOOR_REFUSAL_STATUS, NO_DOOR_KEY)
            return null
        }
        val shut = caller.closed() ?: caller.notOverMessages ?: return caller
        caller.voice.refuse(call, DOOR_REFUSAL_STATUS, shut)
        return null
    }

    /** [call]'s body, read for every provider [caller] may run on; null once [call] has been answered. */
    private suspend fun read(call: ApplicationCall, caller: DoorCaller, lineup: DesktopLineup): JsonObject? {
        val candidates = if (caller is DesktopCaller) lineup.providers + lineup.desktopOnly else lineup.providers
        return body.read(call, caller.voice, candidates, caller.noHead)
    }
}

/** A request the door read, and the providers it was read for. */
private data class DoorRequest(val lineup: DesktopLineup, val request: JsonObject)

/** What every refusal the door answers Desktop with starts with, so a person reading it in the Code tab knows where to
 *  look. */
public const val DESKTOP_ERROR_PREFIX: String = "splice desktop: "

// Claude Code's User-Agent names its entrypoint after the build type. Not an authentication check.
private val CODE_CLIENT = Regex("""^claude-cli/\S+\s+\([^,]+,\s*claude-desktop(?:-3p)?\s*[,)]""")

/** The status the door refuses a key it doesn't hold, or a shut door, with. Claude Code reads a 401 or a 403 from a
 *  Mantle endpoint as AWS's and puts "AWS credentials expired or invalid" or "AWS authentication failed" before
 *  splice's words (seen on 2.1.328), which sent people to AWS for a key splice holds. That branch reads only those two
 *  statuses, so a 400 shows splice's words without it. Until Nov 18, 2026 the door answered 401 and 403. */
internal const val DOOR_REFUSAL_STATUS = HttpStatus.BAD_REQUEST

internal const val NO_DOOR_KEY =
    "Splice credentials expired or invalid · this session's key is not one the door holds: a new `claude` session " +
        "carries the terminal's, and `splice desktop on` gives Claude Desktop its own"

// The header a gateway client may present its key in, in place of Authorization.
internal const val DOOR_API_KEY_HEADER: String = "x-api-key"

// The query a `/v1/models` page is asked with (Claude Code's gateway discovery).
private const val LIMIT_PARAM = "limit"
private const val AFTER_ID = "after_id"
