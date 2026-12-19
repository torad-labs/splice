package splice.server.routing

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import splice.core.server.SERVER_ROOT
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.DelegationDenial
import splice.server.caller.DelegationVerdict
import splice.server.caller.KeyAdmission
import splice.server.caller.ON_BEHALF_OF_HEADER
import splice.server.caller.TurnIdentity
import splice.server.load.DrainGate
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.relay.ChatEndpoint
import splice.server.relay.HeadCommand
import splice.server.relay.ServedCommand
import splice.server.routes.HeadCommandRoute
import splice.server.routes.OpenAiRoute
import splice.server.routes.TeamDoorRoute
import splice.share.server.HEAD_API_ROOT
import splice.share.server.SharedHead
/** A delegation header never falls through to ordinary authentication, even on an open route. */
internal class DelegatedTurnRoute(
    private val parts: ServerParts,
    private val targets: ServerTargets,
    private val keys: KeyAdmission,
    private val drain: DrainGate,
    private val openAi: OpenAiRoute,
    private val heads: HeadCommandRoute,
    private val door: TeamDoorRoute,
) {
    suspend fun answered(
        call: ApplicationCall,
        path: List<String>?,
        chat: OpenAiRoute.Api?,
        voice: RefusalVoice,
    ): Boolean {
        val scope = call.request.headers.getAll(ON_BEHALF_OF_HEADER) ?: return false
        val turn = path?.let { select(call, it, chat) }
        when {
            turn == null -> voice.refuse(call, HttpStatus.FORBIDDEN, "delegation is only allowed on model turns")
            !drain.refused(call, voice) -> serve(call, scope, turn, voice)
        }
        return true
    }

    private suspend fun serve(call: ApplicationCall, scope: List<String>, turn: InferenceRelay, voice: RefusalVoice) {
        when (val verdict = keys.delegation(call, scope)) {
            is DelegationVerdict.Refused -> refuse(call, voice, verdict.denial)
            is DelegationVerdict.Granted -> {
                TurnIdentity.attach(call, verdict.principal)
                turn.answer(verdict.principal.actor)
                parts.keys.keepUse()
            }
        }
    }

    private suspend fun refuse(call: ApplicationCall, voice: RefusalVoice, denied: DelegationDenial) {
        when (denied) {
            DelegationDenial.NoKey -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "a live server key is required")
            DelegationDenial.NotService ->
                voice.refuse(call, HttpStatus.FORBIDDEN, "delegation requires an operator-issued service key")
            DelegationDenial.InvalidTarget ->
                voice.refuse(call, HttpStatus.BAD_REQUEST, "send one canonical owner ID in X-Splice-On-Behalf-Of")
            DelegationDenial.UnavailableTarget ->
                voice.refuse(call, HttpStatus.FORBIDDEN, "the service cannot act for this owner")
        }
    }

    /** Resolve the endpoint once, and retain only an actual inference handler, never a general keyed dispatch. */
    private suspend fun select(call: ApplicationCall, path: List<String>, chat: OpenAiRoute.Api?): InferenceRelay? {
        val name = path.firstOrNull()?.takeUnless { it == SERVER_ROOT } ?: return null
        val rest = path.drop(1)
        val messages = ServerTurnPaths.messages(call, rest)
        val completion = chat?.takeIf(OpenAiRoute.Api::completion)
        if (!messages && completion == null) return null
        return when (val target = targets.resolve(name)) {
            ServerTarget.Door -> doorTurn(call, rest, messages)
            is ServerTarget.Legacy -> headTurn(call, target.head, rest, completion)
            is ServerTarget.Direct -> completion?.let {
                nativeTurn(call, it, target.command, target.endpoint)
            }
            is ServerTarget.Missing -> null
        }
    }

    private fun doorTurn(call: ApplicationCall, rest: List<String>, messages: Boolean): InferenceRelay? =
        if (messages && parts.carriers.gateway != null) {
            InferenceRelay { actor -> door.answer(call, actor, rest) }
        } else {
            null
        }

    private fun headTurn(
        call: ApplicationCall,
        head: SharedHead,
        rest: List<String>,
        chat: OpenAiRoute.Api?,
    ): InferenceRelay? {
        if (chat == null) return InferenceRelay { actor -> heads.answer(call, actor, head, rest) }
        val endpoint = parts.upstreams.legacyChat(head) ?: return null
        return nativeTurn(call, chat, HeadCommand(head), endpoint)
    }

    private fun nativeTurn(
        call: ApplicationCall,
        api: OpenAiRoute.Api,
        command: ServedCommand,
        endpoint: ChatEndpoint,
    ): InferenceRelay = InferenceRelay { actor ->
        openAi.answer(call, OpenAiRoute.Asked(actor, command, endpoint, delegated = true), api)
    }
}

private fun interface InferenceRelay {
    suspend fun answer(actor: ServerKey)
}

internal object ServerTurnPaths {
    val messages: List<String> = listOf(HEAD_API_ROOT, "messages")

    fun messages(call: ApplicationCall, path: List<String>): Boolean =
        call.request.httpMethod == HttpMethod.Post && path == messages
}
