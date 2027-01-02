// NEW: LAN share (docs/specs/lan-share.md). The one way this machine asks a sharing machine anything: a GET with a
// short connect and answer timeout, whose answer is its status and body, or why it could not be had. A node's launch
// (RemoteLaunches) and `splice remote` (ShareDirectory) both ask through it, so a server that is off is said in the
// same words by both. A server-mode server answers only keys, so an ask carries the laptop's key there when it holds
// one. Every ask reads its answer through [read], so a machine that is off, or refuses, is said the same way everywhere.
package splice.share.client

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.server.RemoteAnswer
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.http.HttpClients
import splice.share.server.SHARE_ERROR_PREFIX
import java.math.BigDecimal
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.time.Duration

/** What asking a sharing machine came to. */
internal sealed class ShareAnswer {
    data class Answered(val status: Int, val body: String) : ShareAnswer()

    /** No answer at all: [why] is the connection's own reason (refused, timed out, no route). [sent] when a connection
     *  was made first, so the ask may have arrived though nothing came back. */
    data class Unreachable(val why: String, val sent: Boolean) : ShareAnswer()
}

/** What an ask makes of the body of a 200: the value it asked for, or null when the body is not one. */
internal fun interface BodyReader<T> {
    operator fun invoke(body: String): T?
}

internal class ShareHttp(
    private val io: CoroutineDispatcher,
    /** What to check on a machine whose port refuses. */
    private val unheard: String =
        "share mode is removed, so a machine that has upgraded answers only at its server listener, " +
            "with a key made on it",
) {
    private val http: HttpClient = HttpClients().jdk(
        version = HttpClient.Version.HTTP_1_1,
        connectTimeout = Duration.ofMillis(SHARE_CONNECT_MS),
        // A LAN or tailnet peer is reached directly.
        proxy = HttpClient.Builder.NO_PROXY,
    )
    private val json = SpliceJson.ignoreUnknown
    private val connectSeconds = Duration.ofMillis(SHARE_CONNECT_MS).toSeconds()

    /** [uri]'s answer; with [key], a key a server issued this laptop (server mode, F2), sent as its bearer. A read of
     *  another machine's sessions for the directory waits [answerMs], shorter than a read's default. */
    suspend fun get(uri: URI, key: String? = null, answerMs: Long = SHARE_ANSWER_MS): ShareAnswer =
        withContext(io) { getNow(uri, key, answerMs) }

    /** [get] on the calling thread, for a command that checks one machine after another (status, doctor). */
    fun getNow(uri: URI, key: String? = null, answerMs: Long = SHARE_ANSWER_MS): ShareAnswer {
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(answerMs)).GET()
        if (key != null) builder.header("authorization", "Bearer $key")
        return sent(uri, builder.build(), answerMs)
    }

    /** [uri]'s answer to [body] posted as JSON, waited for [answerMs]. A server-mode sign-in's trade (F2) waits on
     *  the identity provider too, so by default it is given longer than a read; a peer message is given a read's. */
    suspend fun post(uri: URI, body: String, answerMs: Long = SHARE_TRADE_MS): ShareAnswer {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(answerMs))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return withContext(io) { sent(uri, request, answerMs) }
    }

    private fun sent(uri: URI, request: HttpRequest, answerMs: Long): ShareAnswer {
        val sent = Cancellables.runCatchingCancellable { http.send(request, HttpResponse.BodyHandlers.ofString()) }
        return sent.fold(
            onSuccess = { ShareAnswer.Answered(it.statusCode(), it.body()) },
            // java.net.http throws these two for a connection that was never made, and for nothing else.
            onFailure = { failure ->
                val unsent = failure is ConnectException || failure is HttpConnectTimeoutException
                ShareAnswer.Unreachable(why(uri, failure, answerMs), sent = !unsent)
            },
        )
    }

    /** Why [uri] gave no answer in [answerMs], in words the person can act on. java.net.http says a refused port and a
     *  name that doesn't resolve both as a bare ConnectException, told apart only by its causes, and each timeout by
     *  its class. Any other refusal the OS gave (a network or a host that is down) sits at the end of the chain as a
     *  plain SocketException carrying the OS's own words, which are said as they are. */
    internal fun why(uri: URI, failure: Throwable, answerMs: Long = SHARE_ANSWER_MS): String = when (failure) {
        is HttpConnectTimeoutException ->
            "nothing answered within $connectSeconds s; is it on, and on this network?"
        is HttpTimeoutException -> "it took the connection but sent no answer within ${seconds(answerMs)} s"
        else -> refused(uri, failure)
    }

    /** [ms] in seconds, with the part of one it has: 30, or 1.5. */
    private fun seconds(ms: Long): String =
        BigDecimal.valueOf(ms).movePointLeft(MILLIS_DIGITS).stripTrailingZeros().toPlainString()

    /** Why the connection to [uri] was refused, read from [failure]'s causes. */
    private fun refused(uri: URI, failure: Throwable): String {
        val causes = generateSequence(failure) { it.cause?.takeUnless { cause -> cause === it } }
            .take(UNREACHABLE_CAUSE_DEPTH)
        val os = causes.lastOrNull { it is SocketException && it !is ConnectException }
        val host = hostOf(uri.toString())
        return when {
            causes.any { it is UnresolvedAddressException || it is UnknownHostException } ->
                "$host does not resolve on this network"
            causes.any { it is NoRouteToHostException } -> "this network has no route to $host"
            os?.message != null -> "this machine can't reach $host: ${os.message}"
            failure is ConnectException ->
                "nothing is listening on ${uri.authority}; $unheard"
            else -> SafeFailureText.render(failure)
        }
    }

    /** [server]'s [answer] read: [reader]'s value of a 200's body; or why not, said the same for every ask, naming
     *  [server]: it can't be reached, it refused (in its own words, with [unauthorized] added to a 401), or its 200 is
     *  [not] what was asked for, as in "not with a key". */
    fun <T> read(
        server: String,
        answer: ShareAnswer,
        not: String,
        unauthorized: String = "",
        reader: BodyReader<T>,
    ): RemoteAnswer<T> {
        val answered = when (answer) {
            is ShareAnswer.Unreachable -> return RemoteAnswer.Refused("$server can't be reached: ${answer.why}")
            is ShareAnswer.Answered -> answer
        }
        val read = answered.takeIf { it.status == HttpStatus.OK }?.let { reader(it.body) }
        val more = unauthorized.takeIf { answered.status == HttpStatus.UNAUTHORIZED }.orEmpty()
        return when {
            answered.status != HttpStatus.OK -> RemoteAnswer.Refused("$server refused: ${said(answered.body)}$more")
            read == null -> RemoteAnswer.Refused("$server answered, but $not")
            else -> RemoteAnswer.Had(read)
        }
    }

    /** The message of a sharing machine's error [body], without the prefix this machine's own words already say, or
     *  a short note when it sent none. */
    fun said(body: String): String {
        val error = JsonScalars.objectOrNull(json, body)?.get("error") as? JsonObject
        return JsonScalars.str(error, "message")?.removePrefix(SHARE_ERROR_PREFIX) ?: "it gave no reason"
    }

    /** [body] decoded as [T], or null when it is not one: a sharing machine's answer from another build, or not a
     *  sharing machine at all. */
    fun <T> decoded(body: String, serializer: kotlinx.serialization.KSerializer<T>): T? =
        try {
            json.decodeFromString(serializer, body)
        } catch (failure: kotlinx.serialization.SerializationException) {
            HandledFailures.record("share_http.decode_body", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("share_http.decode_body_arg", failure)
            null
        }

    /** The host [server] names (`devbox.lan`, `192.168.1.50`), as said to the person. */
    fun hostOf(server: String): String = URI.create(server).host?.removeSurrounding("[", "]") ?: server
}

// why: a machine on the same LAN accepts in milliseconds; three seconds covers a sleeping Wi-Fi radio waking, and a
// machine that is off is said that soon, before Claude Code starts.
private const val SHARE_CONNECT_MS = 3_000L

// why: the server answers from memory; ten seconds covers a busy machine and still says a hung one.
private const val SHARE_ANSWER_MS = 10_000L

// why: a sign-in's trade is the server asking the identity provider, which it gives fifteen seconds; thirty covers that
// and the server's own part, so the laptop hears the server's reason rather than its own timeout.
private const val SHARE_TRADE_MS = 30_000L

// why: java.net.http wraps a connect failure twice over its cause; a few more links than that still end a chain that
// loops back on itself.
private const val UNREACHABLE_CAUSE_DEPTH = 8

// why: a second is a thousand milliseconds, three decimal places.
private const val MILLIS_DIGITS = 3
