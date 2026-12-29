// What the tests of a head on the anthropic-passthrough wire share: its Fable catalog and provider, and an
// upstream's whole answer.
package splice.head

import com.sun.net.httpserver.HttpServer
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import kotlin.time.Duration.Companion.seconds

/** A fresh catalog of one model: Fable 5 behind the `claude-splice--` prefix, both windows 200,000. */
internal fun fableCatalog(): ModelCatalog = ModelCatalog(
    discoveryPrefix = "claude-splice--",
    models = listOf(ModelEntry("claude-fable-5", "Claude Fable 5", contextWindow = 200_000)),
    defaultContextWindow = 200_000,
)

/** The claude-splice provider pinned to Fable 5, in front of [baseUrl]. */
internal fun fableProvider(
    catalog: ModelCatalog,
    auth: RefreshableAuthProvider,
    baseUrl: String,
): PassthroughProvider = PassthroughProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "anthropic", label = "claude-splice"),
        catalog = catalog,
        pinnedModel = "claude-fable-5",
        auth = auth,
        locations = ProviderLocations(baseUrl = baseUrl),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    ),
    quirks = PassthroughQuirks(providerTag = "claude-splice"),
)

/** A whole Messages stream that answers [text]. */
internal fun messagesStream(text: String = "ok"): String =
    "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n" +
        "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0," +
        "\"content_block\":{\"type\":\"text\"}}\n\n" +
        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0," +
        "\"delta\":{\"type\":\"text_delta\",\"text\":\"$text\"}}\n\n" +
        "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
        "event: message_delta\ndata: {\"type\":\"message_delta\"," +
        "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n" +
        "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

/** Answers every Messages request with [stream], after adding the request's body to [received]. */
internal fun HttpServer.answerMessages(received: MutableList<String>, stream: String) {
    createContext("/v1/messages") { ex ->
        received += ex.requestBody.readAllBytes().decodeToString()
        val body = stream.toByteArray()
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }
}
