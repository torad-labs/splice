// NEW: server mode (docs/specs/server-mode.md, F9). What a Messages turn from a laptop older than the minimum client
// meets before its upgrade notice is served, the same on a command's route and on the team's door: a service key's
// access to the command, then an upstream that takes no turn, then the status the operator set for outdated clients.
// Each route says the refusal in its own voice.
package splice.server.routes

import io.ktor.server.application.ApplicationCall
import splice.http.RefusalVoice
import splice.server.client.ClientMinimum
import splice.server.profile.ServerKey
import splice.server.relay.ServedCommand
import splice.server.relay.TurnAdmission

internal class MessagesUpgrade(
    private val admission: TurnAdmission,
    private val minimum: ClientMinimum,
    private val voice: RefusalVoice,
) {
    /** Whether the outdated turn of [key]'s person on [command] was refused, instead of being [told] to upgrade. */
    suspend fun refuses(call: ApplicationCall, key: ServerKey, command: ServedCommand, told: String): Boolean {
        val denied = if (key.service == null) false else admission.refusesAccess(call, key, command)
        return denied || admission.refusesNotice(call, key, command) || minimum.refused(call, voice, told)
    }
}
