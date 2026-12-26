package splice.head

import io.ktor.server.application.ApplicationCall
import splice.core.client.CLIENT_WINDOW_HEADER
import splice.core.model.CLAUDE_CODE_ONE_MILLION
import splice.core.model.ClientWindow
import splice.core.model.ModelCatalog
import splice.core.model.ModelServeWindows
import splice.core.model.ModelTierSuffix
import splice.core.model.UsageSizing
import splice.core.model.WindowUsage
import splice.storage.model.ClientWindows

/** A request speaks for its divisor; a launch record or a session's older post can only suggest it. */
internal class ClientWindowWitness(private val posted: ClientWindows? = null) {
    fun sizing(
        call: ApplicationCall,
        catalog: ModelCatalog,
        model: String,
        sessionId: String?,
        turn: GatewayTurn? = GatewayTurns.of(call),
    ): UsageSizing {
        val learned = posted?.windowFor(sessionId)
        val session = maxOf(learned ?: 0, sessionLane(catalog, model, turn))
        val evidence = stated(call, model, turn)
            ?: inferred(catalog, model, turn, session, launched(call, catalog, model))
        return WindowUsage(catalog).of(model, evidence, learned)
    }

    private fun stated(call: ApplicationCall, model: String, turn: GatewayTurn?): ClientWindow? {
        val read = turn?.read
        val explicit = (read?.window as? ClientWindow.Stated)?.tokens?.takeIf { it > 0 }
        val tokens = explicit ?: oneMillion(call, read?.asked ?: model)
        return tokens?.let { ClientWindow.Stated(it) }
    }

    private fun inferred(
        catalog: ModelCatalog,
        model: String,
        turn: GatewayTurn?,
        session: Long,
        launch: Long?,
    ): ClientWindow {
        val bound = (turn?.read?.window as? ClientWindow.Bound)?.tokens
        return when {
            bound != null -> ClientWindow.Bound(maxOf(bound, session, launch ?: 0))
            launch != null -> ClientWindow.Stated(launch)
            else -> unstatedWindow(catalog, model, turn != null, session)
        }
    }

    private fun unstatedWindow(
        catalog: ModelCatalog,
        model: String,
        gatewayTurn: Boolean,
        session: Long,
    ): ClientWindow {
        if (session > 0L || !gatewayTurn) return ClientWindow.Hint(session.takeIf { it > 0 })
        if (!catalog.envGoverned(model)) return ClientWindow.Hint(null)
        return gatewayCodeWindow(catalog, model)
    }

    /** Desktop Code-tab sessions carry per-model `autoCompactWindow` caps (`DesktopCodeWindows`) rather than a
     *  head's `pinned_model` launch env; only models below Claude Code's 100k minimum are omitted there. */
    private fun gatewayCodeWindow(catalog: ModelCatalog, model: String): ClientWindow {
        val served = ModelServeWindows.forRow(catalog, model)
        return if (served in 1 until MINIMUM_CODE_WINDOW) {
            ClientWindow.Bound(CLAUDE_CODE_ONE_MILLION)
        } else {
            ClientWindow.Stated(catalog.contextWindowFor(model))
        }
    }

    private fun sessionLane(catalog: ModelCatalog, model: String, turn: GatewayTurn?): Long =
        turn?.clientWindow ?: headLaunch(catalog, model, turn)

    private fun headLaunch(catalog: ModelCatalog, model: String, turn: GatewayTurn?): Long =
        if (turn == null && catalog.envGoverned(model)) catalog.clientLaunchWindow else 0

    // Claude Code strips the 1M suffix before writing the body and can send the opt-in beta instead.
    private fun oneMillion(call: ApplicationCall, asked: String): Long? {
        if (ModelTierSuffix.isOneMillion(asked)) return CLAUDE_CODE_ONE_MILLION
        val betas = call.request.headers.getAll(BETA_HEADER).orEmpty()
        return CLAUDE_CODE_ONE_MILLION.takeIf {
            betas.any { line -> line.split(',').any { it.trim().startsWith(ONE_MILLION_BETA) } }
        }
    }

    // The provider row distinguishes a real Claude ID from the door's Claude-prefixed wrapper.
    private fun launched(call: ApplicationCall, catalog: ModelCatalog, model: String): Long? =
        call.request.headers[CLIENT_WINDOW_HEADER]?.trim()?.toLongOrNull()
            ?.takeIf { it > 0L && catalog.envGoverned(model) }
}

/** Claude Code rejects smaller values for `autoCompactWindow` (`DesktopCodeWindows`).
 *  Never round a serving ceiling up. */
public const val MINIMUM_CODE_WINDOW: Long = 100_000L

private const val BETA_HEADER = "anthropic-beta"
private const val ONE_MILLION_BETA = "context-1m-"
