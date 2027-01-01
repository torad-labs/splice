// NEW: desktop-door (docs/specs/desktop-door.md, decisions 5 and 7); gateway-no-heads. A door turn on its way to its
// provider.
//
// The turn is handed to the provider's own serving (DoorProvider), with the body the door read to route it, as the
// provider runs the model, the name of the door it came through, which its row says, and the window the caller's
// sessions hold: the provider's admission, logins, cooldowns and honest failures all apply, and nothing is relayed to a
// head's server. The caller's own key stays at the door and goes no further.
//
// The window (decision 5): a caller's Claude Code holds one window for the whole session, the one its door declared.
// The provider scales a turn's counts, and a `count_tokens` answer, to the window the turn names. A request of Claude
// Desktop's app mode says its own window (DoorAppWindows), whichever caller it is answered as: another machine's
// Desktop comes in as that machine (NetworkCaller), whose terminal sessions' window is none of Desktop's.
package splice.desktop

import io.ktor.server.application.ApplicationCall
import splice.core.util.JsonWire
import splice.core.util.WallClock
import splice.desktop.record.DesktopLastTurn
import splice.head.GatewayIntent
import splice.head.GatewayRead
import splice.head.GatewayTurn
import splice.storage.speed.SessionSpeeds
import java.time.Instant

internal class DoorRelay(
    private val clock: WallClock,
    private val sessionSpeeds: SessionSpeeds? = null,
) {
    /** [ask] served for [caller] on [route]'s provider as the model it runs there, or counted, to the window the
     *  caller's sessions hold. */
    public suspend fun send(
        call: ApplicationCall,
        caller: DoorCaller,
        route: DoorRoute,
        ask: DoorAsk,
        counting: Boolean,
        intent: GatewayIntent = GatewayIntent(call.request.headers, ask.request, counting),
    ) {
        val request = ask.asking(route.upstream)
        val turn = GatewayTurn(
            JsonWire.bytes(request),
            caller.named,
            sessionWindow(caller, ask),
            read = GatewayRead(
                route.askedModel(ask),
                ask.appWindow,
                request,
                ask.admission?.project,
                intent,
                ask.admission?.others,
            ),
        )
        if (counting) return route.provider.countTokens(call, turn)
        if (intent.main) {
            val at = Instant.ofEpochMilli(clock()).toString()
            caller.sending(DesktopLastTurn(at, intent.session, route.provider.key, ask.model, route.upstream))
            sessionSpeeds?.ran(intent.session, route.upstream, provider = route.provider.booksKey)
        }
        route.provider.serve(call, turn)
    }

    /** The window [caller]'s sessions hold; none for a request of Claude Desktop's app mode, which says its own. */
    private fun sessionWindow(caller: DoorCaller, ask: DoorAsk): Long? =
        if (ask.appMode) null else ask.admission?.window ?: caller.window()
}
