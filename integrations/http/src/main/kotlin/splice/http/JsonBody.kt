// PORT-OF: daemon/control/.../api/JsonBody.kt (itself ControlServer.kt @ a77531a) — invariants unchanged: the request-body JSON parse that
// patchConfig and receiveLaunchRequest each wrote out identically — a cancellation-safe
// parseToJsonElement().jsonObject read that answers null on any failure (malformed body,
// non-object body, or a cancelled request) rather than throwing into the route handler.
package splice.http

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import java.io.IOException

/** The shared `Json { ignoreUnknownKeys = true }` reader for the two routes that accept a JSON body. */
public class JsonBody {
    private val json = SpliceJson.ignoreUnknown

    // null is this function's contract and the failure is answered by the CALLER: every route turns
    // a null body into its own 4xx (see LaunchRoutes.receiveLaunchRequest's safe-by-default comment).
    public suspend fun parse(call: ApplicationCall): JsonObject? = read(call, absent = "")

    /** [parse], for a route whose body may be left out: no body reads as an empty object, never as a malformed one. */
    public suspend fun parseOptional(call: ApplicationCall): JsonObject? = read(call, absent = "{}")

    private suspend fun read(call: ApplicationCall, absent: String): JsonObject? = try {
        json.parseToJsonElement(call.receiveText().ifBlank { absent }).jsonObject
    } catch (failure: IOException) {
        HandledFailures.record("http.jsonBody.read", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("http.jsonBody.parse", failure)
        null
    }
}
