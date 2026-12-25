// NEW: 2026-09-22 — the one network seam `splice models` uses, and its JDK implementation.
//
// A SEPARATE SEAM FROM `splice add`'s (AddHttp) ON PURPOSE. Both carry the request headers a dialect
// wants — an anthropic-passthrough endpoint expects `x-api-key` and `anthropic-version`, an
// openai-chat one a bearer — and both take them from core's ModelListHeaders (AddHttp has since
// 2026-12-15, when `splice add`'s bare bearer was refused by Anthropic). What keeps them apart is
// the answer, below.
//
// IT RETURNS THREE ANSWERS, NOT TWO, AND THAT IS THE WHOLE POINT OF THE TYPE. AddHttp returns null
// for every throwable, so "nothing is listening" and "that URL does not parse" arrive identical.
// This verb then labels a local provider's silence "not running" — which would have been printed
// over a malformed `models_url` or a TLS failure, telling the operator to start a process that is
// already running. A transport fault keeps its rendered reason; only a refused connection is
// absence. (Raised in review of this file, 2026-09-22.)
//
// ONE ASK PER REQUEST A ROUND (Dec 15, 2026). The daemon asks every head and every gateway provider at once, and a
// head and the provider it serves under another key send one endpoint the same request: one daemon asked six
// vendors twice per refresh, and the two answers of one endpoint in one refresh could disagree (one timed out, the
// other got a 503). An AskRound sends each request once and hands its answer to every ask of the round that sends it.
// Only the answer is shared, never what an ask makes of it, so a key's dialect, remedy, filters and kept list are its
// own. The request is the identity, not the provider's config, because the request is what decides the answer: a key
// whose legacy knobs, models_url, extra headers or credential differ sends another request and is asked for itself.
package splice.models.list

import splice.core.topology.Dialect
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.http.HttpClients
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException

// why: matches `splice add`'s probe budget (AddHttp.PROBE_TIMEOUT_S). This verb asks every provider
// in turn, so the whole report costs at most this per unreachable one; a remote list is a few KiB
// and answers in well under a second, and a local runtime refuses instantly when it is down.
private const val LIST_TIMEOUT_S = 10L

/** What asking one URL yielded. */
internal sealed class ModelsAnswer {
    /** The endpoint answered, whatever it said — a 401 is an answer. */
    data class Answered(val status: Int, val body: String) : ModelsAnswer()

    /** Nothing accepted a connection at that address: the one failure that means "not running". */
    data class NotListening(val detail: String) : ModelsAnswer()

    /** The request could not be made or completed for any OTHER reason — a URL that does not parse,
     *  a header the client refuses, a TLS failure, a protocol error. A fault with a name, never
     *  absence, so a caller cannot print "not running" over it. [sent] says whether the request went
     *  out: one the network failed (no answer in time, TLS, a dropped connection) can go through when
     *  asked again, and one that could not be made fails the same way every time it is asked. */
    data class Failed(val detail: String, val sent: Boolean) : ModelsAnswer()
}

/** One GET. Total: every outcome is one of [ModelsAnswer]'s three, so nothing collapses to null. */
internal fun interface ModelsHttp {
    operator fun invoke(url: String, headers: Map<String, String>): ModelsAnswer
}

internal class JdkModelsHttp(private val client: HttpClient = HttpClients().jdk()) : ModelsHttp {

    override fun invoke(url: String, headers: Map<String, String>): ModelsAnswer = Cancellables
        .runCatchingCancellable {
            // URI.create, not URI(): the constructor throws the checked URISyntaxException, which
            // escapes the catch and aborts every later provider; create() raises it as the
            // IllegalArgumentException this seam classifies as Failed.
            val builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(LIST_TIMEOUT_S))
                .GET()
            headers.forEach { (name, value) -> builder.header(name, value) }
            val reply = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            ModelsAnswer.Answered(reply.statusCode(), reply.body())
        }
        .getOrElse(::classify)

    /** A refused or timed-out CONNECTION is the only absence; the JDK wraps it, so the whole cause
     *  chain is walked rather than the top frame alone. An I/O failure anywhere in it means the request
     *  went out; the rest (a URL that does not parse, a header the client refuses) never left. */
    private fun classify(failure: Throwable): ModelsAnswer {
        val chain = generateSequence(failure, Throwable::cause).toList()
        val refused = chain.any { it is ConnectException || it is HttpConnectTimeoutException }
        return if (refused) {
            ModelsAnswer.NotListening(SafeFailureText.render(failure))
        } else {
            ModelsAnswer.Failed(named(chain) ?: SafeFailureText.render(failure), sent = chain.any { it is IOException })
        }
    }

    /** V4-268: the failures the client names, in splice's words. SafeFailureText withholds all three
     *  (none is on its allowlist), so a list that was merely slow read "message withheld". */
    private fun named(chain: List<Throwable>): String? = when {
        chain.any { it is HttpTimeoutException } -> "no answer within $LIST_TIMEOUT_S s"
        chain.any { it is SSLException } -> "the TLS connection failed"
        chain.any { it is URISyntaxException } -> "the URL does not parse"
        else -> null
    }
}

/** One round of model-list asks: a daemon start, a refresh, a recheck. Asks that send one endpoint the same request
 *  (the same URL and headers, the credential among them) in a round are answered by one exchange. A round keeps its
 *  answers only while it runs: the next round asks again. */
public class AskRound {
    private val asked = ConcurrentHashMap<AskedRequest, CompletableFuture<ModelsAnswer?>>()

    /** [http]'s answer to [url] with [headers], sent once in this round. An ask cut short before its answer came
     *  (its head's deadline, the daemon's stop) leaves nothing to share, and an ask waiting on it sends the request
     *  itself. */
    internal fun answer(url: String, headers: Map<String, String>, http: ModelsHttp): ModelsAnswer {
        val request = AskedRequest(url, headers.entries.associate { (name, value) -> name.lowercase() to value })
        val mine = CompletableFuture<ModelsAnswer?>()
        val first = asked.putIfAbsent(request, mine) ?: return send(request, headers, mine, http)
        // Blocks this ask's thread, which is off every request path and bounded by its own deadline.
        return first.get() ?: answer(url, headers, http)
    }

    private fun send(
        request: AskedRequest,
        headers: Map<String, String>,
        mine: CompletableFuture<ModelsAnswer?>,
        http: ModelsHttp,
    ): ModelsAnswer {
        var answered: ModelsAnswer? = null
        try {
            return http(request.url, headers).also { answered = it }
        } finally {
            if (answered == null) asked.remove(request, mine)
            mine.complete(answered)
        }
    }

    /** Held only while the round runs. Its headers carry the credential, so it never prints them. */
    private data class AskedRequest(val url: String, val headers: Map<String, String>) {
        override fun toString(): String = "AskedRequest($url)"
    }
}

/** One-way key a kept model list is filed under: the asked URL, the headers that identify the request
 *  (case-insensitive; a renewable token is named by its login, ModelsProbe.keptAs) and the dialect's reading. Keys that
 *  ask one endpoint as one account share one kept list on disk, and no credential ever appears in a filename or log
 *  line. */
internal object RosterRequestKey {
    fun of(url: String, headers: Map<String, String>, dialect: Dialect): String {
        val digest = MessageDigest.getInstance("SHA-256")
        update(digest, dialect.name)
        update(digest, url)
        headers.entries
            .associate { (name, value) -> name.lowercase() to value }
            .toSortedMap()
            .forEach { (name, value) ->
                update(digest, name)
                update(digest, value)
            }
        return "$REQUEST_KEY_PREFIX${HexFormat.of().formatHex(digest.digest()).take(REQUEST_KEY_HEX)}"
    }

    private fun update(digest: MessageDigest, field: String) {
        digest.update(field.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
    }
}

/** What every request key starts with, so the lists filed under one are told from the older per-head ones. */
internal const val REQUEST_KEY_PREFIX: String = "request-"

// why: 24 hex characters (96 bits) of SHA-256 keep request-keyed roster cache filenames compact and collision-free.
private const val REQUEST_KEY_HEX = 24
