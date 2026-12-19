// Shared webhook POST transport for alert deliveries (AlertDelivery) and test sends (AlertRoutes).
//
// Uses one bounded Ktor Java client from `:integrations-http` (HttpClients) instead of constructing separate
// per-class HTTP pools, and keeps V4-295's secret-safe failure formatting in one place.
package splice.usage.alerts

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.http.HttpClients
import java.net.URI

// why: an alert or test send waits for one network round trip to an operator-chosen endpoint, never longer —
// a dead endpoint must not pile up coroutines behind a day's worth of warnings.
private const val WEBHOOK_TIMEOUT_MS = 10_000L

private const val UNNAMED_HOST = "a host the URL does not name"

/** Shared `{"text": ...}` webhook sender backed by one bounded Ktor Java [HttpClient]. */
public class WebhookClient(
    private val client: HttpClient = HttpClients().ktorJava(timeoutMs = WEBHOOK_TIMEOUT_MS),
) : AutoCloseable {
    /** Posts `{"text": text}` to [url], returning the HTTP status code or a cancellable-safe failure. */
    public suspend fun postText(url: String, text: String): Result<HttpStatusCode> =
        Cancellables.runCatchingCancellable {
            val body = buildJsonObject { put("text", text) }.toString()
            client.post(url) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }.status
        }

    override fun close() {
        client.close()
    }
}

/** A failed webhook POST said without its message (V4-295): Ktor's timeouts put the whole URL in theirs
 *  ('Request timeout has expired [url=…'), and a webhook often carries its secret in the path (AlertStore's
 *  validate). The failure's class names what failed; the host is all of the URL that is said. Shared with
 *  AlertRoutes.test, so the console's answer and the head's log line cannot drift apart. */
internal class WebhookFailure(private val url: String) {
    fun of(failure: Throwable): String = "${failure::class.simpleName ?: "an unnamed failure"} reaching ${host()}"

    private fun host(): String = Cancellables.runCatchingCancellable { URI.create(url).host }.fold(
        onSuccess = { it ?: UNNAMED_HOST },
        onFailure = { failure ->
            HandledFailures.record("webhook_failure.parse_host", failure)
            UNNAMED_HOST
        },
    )
}
