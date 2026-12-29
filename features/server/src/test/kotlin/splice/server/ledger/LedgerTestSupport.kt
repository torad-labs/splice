// What the ledger's tests share (docs/specs/server-mode.md, F5): a turn's row, the rows a server's ledger file holds,
// and a turn sent to the listener without waiting for its answer.
package splice.server.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/** A served turn of [person]'s that arrived at [at]. */
internal fun sampleRow(person: String, at: String = "2026-11-16T14:00:00Z") = LedgerRow(
    at = at,
    person = person,
    device = "spk_test",
    command = "claude-team",
    route = ROUTE_MESSAGES,
    status = 200,
    outcome = "ok",
    promptTokens = 1200,
    durationMs = 40,
)

/** Every row the ledger file of the server whose state is in [state] holds, oldest first; none before there is one. */
internal fun ledgerFileRows(state: Path): List<JsonObject> {
    val file = state.resolve("server").resolve("ledger.jsonl")
    if (!Files.exists(file)) return emptyList()
    return Files.readAllLines(file).filter(String::isNotBlank).map { Json.parseToJsonElement(it).jsonObject }
}

/** Sends a turn with [key] to `claude-team` on the listener at [port], and gives back its answer to come. */
internal fun sendTurn(http: HttpClient, port: Int, key: String): CompletableFuture<HttpResponse<String>> {
    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/claude-team/v1/messages"))
        .header("Content-Type", "application/json")
        .header("x-api-key", key)
        .POST(HttpRequest.BodyPublishers.ofString("""{"model":"m","messages":[]}"""))
    return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
}
