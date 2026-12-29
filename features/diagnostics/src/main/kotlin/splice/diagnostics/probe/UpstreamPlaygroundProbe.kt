// NEW: V4-133, FEATURES.md §5/§6 — the :app-side implementation of
// splice.diagnostics.playground.PlaygroundProbe: POST /api/playground's ONE independent upstream call.
//
// NAMED UpstreamPlaygroundProbe, NOT PlaygroundProbe: the fun interface it implements already owns
// that name in splice.control.api, and a same-named concrete class one package over is exactly the
// self-referential-import confusion a route implemented beside its own port would invite.
//
// THE TURN'S OWN REQUEST (V4-444): the body is what the head's own provider builds (Provider.buildTurn)
// from the one-message turn Claude Code would send with this prompt, posted to the provider's own URL
// under the provider's and the turn's headers, composed by the transport's own UpstreamHeaders. Until
// a check of 0e22c018b this file hand-built each dialect's body, a second copy of the request
// shape that had drifted from the turn path: ChatGPT refused every send with 400 "Input must be a list".
// One builder means the Playground succeeds and fails exactly where a turn would.
//
// ONE SHOT, NO PIPELINE: this bypasses :features-turns's TurnDriver, so there is no retry loop and no account rotation.
// Deviation from V4-133 (Oct 12, 2026): the send IS recorded, because it is real spend. The head's own budget
// weighs it first (a block refuses it and leaves an Over budget row), the head's own stream translator reads its tokens
// (PlaygroundUsage), and the head writes its Requests row, economics entry and budget spend (CompareSends), the row
// flagged Compare and with no session. No trace is kept. The builder writes nothing for a turn with no tools
// (code mode engages only on one that has them). The credential is the one a real turn would use: on a command with
// two or more logins, the login its pool would choose next, with that login's own headers on top of the provider's,
// and named in the echoed request; otherwise the head's own (PlaygroundHead.auth, which is ManagedHead.auth, the same
// instance the head's provider was built with).
package splice.diagnostics.probe

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.discard
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.auth.AuthProvider
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.diagnostics.playground.PlaygroundBlocked
import splice.diagnostics.playground.PlaygroundFailure
import splice.diagnostics.playground.PlaygroundFailureKind
import splice.diagnostics.playground.PlaygroundHead
import splice.diagnostics.playground.PlaygroundOutcome
import splice.diagnostics.playground.PlaygroundProbe
import splice.diagnostics.playground.PlaygroundResult
import splice.head.usage.CompareSendRecord
import splice.head.usage.CompareSends
import splice.head.usage.ProviderReply
import splice.head.usage.ProviderReplyObserver
import splice.head.usage.ProviderReplySender
import splice.http.HttpClients
import splice.launch.LaunchModelSelection
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.failure.FailedReply
import splice.upstream.failure.ForeignCredential
import splice.upstream.transport.HeaderRedaction
import splice.upstream.transport.UpstreamHeaders
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Instant

// why: matches UpstreamTransport's own connect budget — a playground probe is not a special client.
private const val CONNECT_TIMEOUT_MS = 10_000L

// why: one interactive turn, not a conversation, so a full minute is generous rather than tight — long
// enough for a slow vendor to finish its stream without holding the route open indefinitely.
private const val REQUEST_TIMEOUT_MS = 60_000L

// why: a playground reply is a debugging echo of ONE turn, not a served conversation — capped well
// under a real turn's budget so one slow or huge vendor response cannot hold the route open forever.
private const val MAX_RESPONSE_BYTES = 200_000

public class UpstreamPlaygroundProbe(
    private val providers: PlaygroundProviders,
    private val client: HttpClient = HttpClients().ktorJava(REQUEST_TIMEOUT_MS, CONNECT_TIMEOUT_MS),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) : PlaygroundProbe {
    private val json = SpliceJson.ignoreUnknown
    private val usage = PlaygroundUsage()

    // Each step below is its own function (ReturnCount: max 3 per function) rather than one long
    // chain of guards — the same split CaptureRoutes.write/PlaygroundRoute.run use for the same wall.

    /** [model] null runs the head's pinned model. A named one is sent as written, and an id its provider
     *  does not serve comes back as the provider's own answer, shown like any other. */
    override suspend fun run(head: PlaygroundHead, prompt: String, model: String?): PlaygroundOutcome {
        val target = providers.target(head.key)
            ?: return PlaygroundFailure(
                "head '${head.key}' has no running provider to send through",
                PlaygroundFailureKind.NO_PROVIDER,
            )
        if (target.poolClosed) {
            return PlaygroundFailure(
                "no login of '${head.key}' can serve now; Accounts says when the first comes back",
                PlaygroundFailureKind.NO_CREDENTIAL,
            )
        }
        val selected = PlaygroundTurn.model(target.provider, model)
            ?: return PlaygroundFailure(LaunchModelSelection.PINNED_MODEL_UNAVAILABLE)
        return withCredentials(head, target, prompt, selected)
    }

    private suspend fun withCredentials(
        head: PlaygroundHead,
        target: PlaygroundTarget,
        prompt: String,
        model: String,
    ): PlaygroundOutcome {
        val login = target.login
        val auth = login?.auth ?: target.auth ?: head.auth
        val creds = Cancellables.runCatchingCancellable { auth.credentials() }
            .getOrElse { return PlaygroundFailure("reading credentials failed: ${SafeFailureText.render(it)}") }
        return when {
            creds == null -> PlaygroundFailure(
                "head '${head.key}' has no credential configured",
                PlaygroundFailureKind.NO_CREDENTIAL,
            )
            creds is Credentials.ClientForwarded -> {
                val why = "head '${head.key}' forwards the caller's own auth; playground has none to send"
                PlaygroundFailure(why, PlaygroundFailureKind.CALLER_AUTH)
            }
            else -> build(
                target.provider,
                Sender(creds, login, auth, target.observer, target.sends, head.key),
                model,
                prompt,
            )
        }
    }

    /** Captured before sending, so a later pool choice or head replacement cannot own this reply. */
    private data class Sender(
        val creds: Credentials,
        val login: PlaygroundLogin?,
        val auth: AuthProvider,
        val observer: ProviderReplyObserver?,
        val sends: CompareSends?,
        val head: String,
    )

    private suspend fun build(
        provider: Provider,
        sender: Sender,
        model: String,
        prompt: String,
    ): PlaygroundOutcome {
        val turn = Cancellables.runCatchingCancellable {
            PlaygroundTurn.build(provider, model, prompt)
        }.getOrElse { return PlaygroundFailure("building the request failed: ${SafeFailureText.render(it)}") }
        return send(provider, sender, turn)
    }

    private suspend fun send(provider: Provider, sender: Sender, turn: BuiltTurn): PlaygroundOutcome {
        val model = turn.meta.route.upstreamModel
        sender.sends?.admit(model, sender.login?.label)?.let {
            return PlaygroundBlocked(sender.head, it.message, it.amounts)
        }
        val row = CompareSendRecord(sender.sends, model, sender.login?.label, clock)
        val url = provider.upstreamUrl
        val creds = sender.creds
        // The login's headers ride ON TOP of the provider's, as on a real turn (SseRoundPost).
        val own = sender.login?.headers?.invoke(creds).orEmpty()
        val headers = UpstreamHeaders.compose(creds, provider.extraHeaders(creds) + own + turn.extraHeaders)
        val replySender = ProviderReplySender(
            sender.auth,
            headers,
            sender.login?.label,
            (creds as? Credentials.ApiKey)?.header,
            sender.login?.selectedAccount,
            CredentialKey.fromHeaders(headers, (creds as? Credentials.ApiKey)?.header),
        )
        // every way out past admit() leaves the row and the spend (CompareSendRecord)
        return row.around(
            send = {
                val statement = client.preparePost(url) {
                    headers { headers.forEach { (name, value) -> append(name, value) } }
                    contentType(ContentType.Application.Json)
                    setBody(turn.requestBody.toString())
                }
                sender.observer?.posted(replySender)
                statement.execute { sent -> response(provider, sender, turn, replySender, Sent(url, sent, row)) }
            },
            failed = { PlaygroundFailure("upstream call to $url failed: ${SafeFailureText.render(it)}", kindOf(it)) },
        )
    }

    /** A send the timeouts above cut, told by its type: the page says "Timed out" for these and names a lost
     *  connection for the rest. */
    private fun kindOf(failure: Throwable): PlaygroundFailureKind = when (failure) {
        is HttpRequestTimeoutException, is ConnectTimeoutException -> PlaygroundFailureKind.TIMED_OUT
        is SocketTimeoutException, is HttpTimeoutException -> PlaygroundFailureKind.TIMED_OUT
        else -> PlaygroundFailureKind.CALL_FAILED
    }

    /** Header acceptance is published before reading the body, even if that stream later fails. */
    private suspend fun response(
        provider: Provider,
        sender: Sender,
        turn: BuiltTurn,
        replySender: ProviderReplySender,
        posted: Sent,
    ): PlaygroundResult {
        val (url, sent) = posted
        val creds = sender.creds
        val at = clock()
        sender.observer?.observed(ProviderReply(sent.status.value, at), replySender)
        (sender.auth as? RefreshableAuthProvider)?.upstreamAnswered(sent.status.value, sent.status.isSuccess())
        val preview = ReplyPreview(MAX_RESPONSE_BYTES)
        val read = coroutineScope {
            val body = preview.copy(this, sent.bodyAsChannel())
            // What the usage reader leaves unread is still part of what the page shows.
            usage.of(provider, turn, sent.status.value, sent.status.isSuccess(), body).also { body.discard() }
        }
        if (!sent.status.isSuccess()) {
            sender.observer?.observed(refusal(provider, sender, sent, preview.text(), at), replySender)
        }
        posted.row.write(read.outcome, read.usage)
        val requestJson = buildJsonObject {
            sender.login?.let { put("account", it.label) }
            // the id the send's Requests row carries, so the console opens this send on Activity
            put("turn_id", posted.row.id)
            put("url", url)
            putJsonObject("headers") { redacted(replySender.requestHeaders, creds).forEach { (k, v) -> put(k, v) } }
            put("body", turn.requestBody)
        }
        val responseJson = buildJsonObject {
            put("status", sent.status.value)
            put("body", parseOrRaw(preview.shown()))
        }
        return PlaygroundResult(requestJson, responseJson)
    }

    /** A refusal read once, by the head's own reader, where its status, headers and body are all in hand: the reading
     *  a turn's attempt makes of the same reply (failure-handling slice 3), so the usage plane holds the login for
     *  what the reply was and reads no body of its own. */
    private fun refusal(provider: Provider, sender: Sender, sent: HttpResponse, body: String, at: Long): ProviderReply {
        val reply = FailedReply(
            status = sent.status.value,
            headers = sent.headers.entries().associate { (name, values) -> name to values.joinToString() },
            body = body,
            owner = sender.auth.owner,
            sent = ForeignCredential.sentKey(sender.creds),
            answeredAt = Instant.ofEpochMilli(at),
        )
        return ProviderReply(reply.status, at, provider.replies.http(reply), provider.replies.planLimit(reply))
    }

    /** The request as it went out and the answer's headers, kept with the send's record. */
    private data class Sent(val url: String, val response: HttpResponse, val row: CompareSendRecord)

    /** Every header that may carry a credential, by the trace's own rule, and the credential's own header by
     *  name whatever it is called, read as redacted. */
    private fun redacted(headers: Map<String, String>, creds: Credentials): Map<String, String> {
        val own = CredentialKey.headers(creds, emptyMap()).keys.map(String::lowercase).toSet()
        return HeaderRedaction.redact(headers).mapValues { (name, value) ->
            if (name.lowercase() in own) HeaderRedaction.REDACTED else value
        }
    }

    private fun parseOrRaw(text: String): JsonElement =
        Cancellables.runCatchingCancellable { json.parseToJsonElement(text) }.getOrElse { failure ->
            HandledFailures.record("probe.playground.parse_response_json", failure)
            buildJsonObject { put("raw", text) }
        }
}
