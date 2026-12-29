// The body of a door turn, read before anything is routed: the local door's (DesktopDoor) and a team's (TeamDoor).
package splice.desktop

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.http.CappedBodies
import splice.http.RefusalVoice

internal class DoorBody {
    private val json = SpliceJson.ignoreUnknown

    /** [call]'s body as a JSON object, or null once [call] has been answered: with none of [providers] to take it, as
     *  [noProvider] says, a body past what the widest of them takes, or a body that is not JSON. */
    suspend fun read(
        call: ApplicationCall,
        voice: RefusalVoice,
        providers: List<DoorProvider>,
        noProvider: String,
    ): JsonObject? {
        val widest = providers.maxByOrNull { it.maxRequestBytes }
            ?: return null.also { voice.refuse(call, HttpStatus.BAD_REQUEST, noProvider) }
        val body = CappedBodies(voice).read(call, widest.maxRequestBytes, widest.requestReadTimeoutMs) ?: return null
        return JsonScalars.objectOrNull(json, body.decodeToString())
            ?: null.also { voice.refuse(call, HttpStatus.BAD_REQUEST, "the request body is not a JSON object") }
    }
}
