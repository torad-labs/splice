// Wave 6: the HTTP side of the meter signal probe, split from MeterSignals so the HTTP client and
// the CLI process adapter live in their own files.
package splice.server.ledger

import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** HTTP url probe for a cost meter: affirmative 2xx means the meter is active. */
internal class MeterHttpProbe {
    private val http = lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(METER_PROBE_SECONDS))
            .followRedirects(HttpClient.Redirect.NEVER).build()
    }

    fun close() {
        if (http.isInitialized()) http.value.shutdownNow()
    }

    fun active(url: String): Boolean {
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(METER_PROBE_SECONDS)).build()
        val response = http.value.send(request, HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { response.statusCode() in ACTIVE_STATUS }
    }
}

private val ACTIVE_STATUS = HTTP_OK until HTTP_MULT_CHOICE
