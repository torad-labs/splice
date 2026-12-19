package splice.server.routing

import io.ktor.server.application.ApplicationCall
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.relay.HeadCommand
import splice.server.routes.HeadCommandRoute
import splice.server.routes.OpenAiRoute
import splice.server.routes.TeamDoorRoute
import splice.share.server.SharedHead
/** Sends an already admitted caller to the command's dialect. It never admits a key or accounts for the request. */
internal class OrdinaryCommandRoutes(
    private val targets: ServerTargets,
    private val parts: ServerParts,
    private val openAi: OpenAiRoute,
    private val heads: HeadCommandRoute,
    private val door: TeamDoorRoute,
    private val voice: RefusalVoice,
) {
    suspend fun answered(
        call: ApplicationCall,
        key: ServerKey,
        name: String,
        rest: List<String>,
        chat: OpenAiRoute.Api?,
    ): Boolean {
        when (val target = targets.resolve(name)) {
            ServerTarget.Door -> door.answer(call, key, rest)
            is ServerTarget.Legacy -> legacy(call, key, target.head, rest, chat)
            is ServerTarget.Direct -> {
                if (chat == null) return false
                openAi.answer(call, OpenAiRoute.Asked(key, target.command, target.endpoint), chat)
            }
            is ServerTarget.Missing -> {
                val reply = if (chat == null) voice else openAi.voice
                val why = "${parts.heads.machine} offers no command named '$name'; it offers ${target.offers}"
                reply.refuse(call, HttpStatus.NOT_FOUND, why)
            }
        }
        return true
    }

    private suspend fun legacy(
        call: ApplicationCall,
        key: ServerKey,
        head: SharedHead,
        rest: List<String>,
        chat: OpenAiRoute.Api?,
    ) {
        val endpoint = chat?.let { parts.upstreams.legacyChat(head) }
        if (chat != null && endpoint != null) {
            openAi.answer(call, OpenAiRoute.Asked(key, HeadCommand(head), endpoint), chat)
        } else {
            heads.answer(call, key, head, rest)
        }
    }
}
