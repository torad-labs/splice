// NEW: gateway Responses. What a relayed request's client is told when there is no stream to hand it, and what the
// provider's logins are told of how the request went. A refusal is answered as an HTTP status with an error in
// OpenAI's shape, the one a Responses client reads a message out of.
//
// A refusal of the upstream's own goes back as the upstream sent it: its status, its error body and the wait its
// Retry-After named. The client that speaks Responses reads those (a `code` such as `insufficient_quota` or
// `model_not_found`, a 429 apart from a 503) and takes a different path on each, so a status and words chosen for
// Claude Code would send it down the wrong one. The upstream's other reply headers do not come back with a refusal.
//
// Two of the upstream's refusals are not the client's to read: a 401 and a 403 are about the login splice holds, and
// a Responses client that is told 401 asks for its own key again, which is not the key that was refused. Those, and
// every refusal splice makes itself, are told with the status and the words every client of splice gets for the
// same cause (ClientWire, the provider's voice); the upstream's body is kept only where that status is its own.
package splice.head.relay

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import splice.core.failure.ClientWire
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.HeadVoice
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.perf.OutcomeTags
import splice.core.perf.PerfKeys
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LoopbackOverride
import splice.core.wire.WholeSeconds
import splice.head.HeadDeps
import splice.head.hold.HeadOwnLogin
import splice.http.RefusalShape
import splice.http.RefusalVoice
import splice.upstream.Provider
import splice.upstream.credentials.Selection
import splice.upstream.transport.HeaderRedaction
import splice.upstream.transport.NoPlaceLeft
import splice.upstream.transport.SseFrameTooLarge
import splice.upstream.transport.StreamTornBeforeClient
import splice.upstream.transport.TransportFaults
import splice.upstream.transport.TurnDeclined
import splice.upstream.transport.UpstreamAuthMissing
import splice.upstream.transport.UpstreamEnding
import splice.upstream.transport.UpstreamFailed

internal class RelayAnswers(private val provider: Provider, private val deps: HeadDeps, private val voice: HeadVoice) {
    private val shape = RefusalVoice("", RefusalShape.OPENAI)
    private val ownLogin = HeadOwnLogin(provider.auth, deps.traffic.upstream.ownLogin)

    /** Splice itself does not send the request: [cause] says why, and the row reads [outcome]. */
    suspend fun refuse(call: ApplicationCall, run: RelayRun, cause: FailureCause, outcome: OutcomeTag) {
        run.outcome = outcome.wire
        say(call, cause, null)
    }

    /** No login of the provider's can send the request: none is signed in, or the provider refused the ones there
     *  are until their owner acts. */
    suspend fun noLogin(call: ApplicationCall, run: RelayRun, selection: Selection.Exhausted) {
        val blocked = selection.blocked
        val cause = if (blocked == null) {
            FailureCause.Splice.NoLogin(provider.loginCommand.ifEmpty { null })
        } else {
            FailureCause.Provider.Forbidden(block = blocked)
        }
        run.outcome = if (blocked == null) OutcomeTag.AUTH_MISSING.wire else OutcomeTags.failure(cause)
        say(call, cause, null)
    }

    /** The upstream's stream was handed to the client, as far as it went. */
    fun delivered(run: RelayRun) {
        val outcome = run.streamed()
        run.outcome = outcome.wire
        if (outcome == OutcomeTag.OK) run.account?.markTurnSucceeded() ?: ownLogin.served()
        if (outcome == OutcomeTag.UPSTREAM_FAILED) {
            deps.log("[${provider.key}] relayed response for ${run.model} did not end well, ${unfinished(run)}\n")
        }
    }

    private fun unfinished(run: RelayRun): String {
        val torn = run.torn
        return when {
            torn != null -> "its stream broke: ${torn::class.simpleName}"
            run.ended == null -> "its stream ended without saying how the response ended"
            else -> "its last event says the response failed"
        }
    }

    /** No stream came: the send ended as [ending] says, before any of an answer reached the client. Null is a send
     *  that ran out of time to wait, which only a turn with a budget of waits can meet. */
    suspend fun ended(call: ApplicationCall, run: RelayRun, ending: UpstreamEnding?) {
        val cause = causeOf(ending)
        run.outcome = outcomeOf(ending, cause)
        val failed = ending as? UpstreamFailed
        failed?.evidence?.status?.let { run.perf.setCount(PerfKeys.PROVIDER_STATUS, it.toLong()) }
        tellLogin(run, ending)
        // The upstream's words, with any header value it quoted taken out, for the journal alone.
        val said = failed?.evidence?.message?.let(HeaderRedaction::redactText)?.take(LOGGED_CHARS).orEmpty()
        deps.log("[${provider.key}] relayed response for ${run.model} got no stream: ${run.outcome} $said\n")
        // A send the client's hang-up cancelled ends here with nobody to tell.
        if (!run.started && !run.clientLeft) say(call, cause, failed?.evidence)
    }

    private fun causeOf(ending: UpstreamEnding?): FailureCause = when (ending) {
        null -> FailureCause.Splice.Internal()
        is UpstreamAuthMissing -> FailureCause.Splice.NoLogin(provider.loginCommand.ifEmpty { null }, ending.why)
        is UpstreamFailed -> ending.ending
        is StreamTornBeforeClient -> unreachable(ending.cause)
        is NoPlaceLeft -> unreachable(ending.cause).copy(noneOf = ending.places)
        is SseFrameTooLarge -> FailureCause.Path.Torn(Tear.OVERSIZED_EVENT, toolOpen = false)
        is TurnDeclined -> ending.cause
    }

    private fun unreachable(error: Throwable): FailureCause.Path.Unreachable =
        TransportFaults.of(error, local = LoopbackOverride.isLoopback(provider.upstreamUrl))

    private fun outcomeOf(ending: UpstreamEnding?, cause: FailureCause): String = when (ending) {
        is UpstreamAuthMissing -> OutcomeTag.AUTH_MISSING.wire
        is TurnDeclined -> OutcomeTag.REFUSED.wire
        is UpstreamFailed -> when {
            ending.planLimit != null -> OutcomeTag.PLAN_LIMIT
            ending.cause is FailureCause.Provider.Limited -> OutcomeTag.RATE_LIMITED
            ending.cause is FailureCause.Provider.NeedsPayment -> OutcomeTag.RATE_LIMITED
            else -> OutcomeTag.UPSTREAM_FAILED
        }.wire
        null, is StreamTornBeforeClient, is NoPlaceLeft, is SseFrameTooLarge -> OutcomeTags.failure(cause)
    }

    /** What the provider said of the login the request ran on, kept where a turn's is: a pooled login on its
     *  account, the provider's one login on the provider. */
    private fun tellLogin(run: RelayRun, ending: UpstreamEnding?) {
        val cause = (ending as? UpstreamFailed)?.cause
        val account = run.account
        if (account == null) {
            if (cause is FailureCause.Provider.Forbidden) cause.block?.let(ownLogin::refused)
            if (cause is FailureCause.Provider.AuthRejected) ownLogin.rejected()
            return
        }
        when {
            ending is UpstreamAuthMissing -> account.markCredentialMissing()
            cause is FailureCause.Provider.AuthRejected -> account.markCredentialUnavailable()
            cause is FailureCause.Provider.Forbidden -> cause.block?.let(account::markCredentialUnavailable)
        }
    }

    private suspend fun say(call: ApplicationCall, cause: FailureCause, upstream: FailureEvidence?) {
        val answer = ClientWire.answer(cause, BEFORE_ANY_STREAM)
        val ours = answer.status ?: error("an answer before any stream is an HTTP status")
        val theirs = upstream?.takeIf { it.status == ours || it.status !in ABOUT_THE_LOGIN }
        val status = theirs?.status
        val own = theirs?.body
            ?.let { JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, it) }
            ?.takeIf { it[UPSTREAM_ERROR] is JsonObject }
        if (status != null && own != null) {
            theirs.retryAfterMs?.let { wait ->
                call.response.header(HttpHeaders.RetryAfter, WholeSeconds.of(wait).toString())
            }
            call.respondText(JsonWire.string(own), ContentType.Application.Json, HttpStatusCode.fromValue(status))
            return
        }
        val line = voice.anyTurn.ending(cause, BEFORE_ANY_STREAM, answer).text
        call.respondText(shape.body(ours, line), ContentType.Application.Json, HttpStatusCode.fromValue(ours))
    }
}

/** Where every answer that is not the stream is told: as a status, before any stream. */
private val BEFORE_ANY_STREAM = Position(Moment.ADMISSION, streamBegan = false)
private const val UPSTREAM_ERROR = "error"

/** The upstream's statuses that speak of the login splice sent the request on, not of the request. */
private val ABOUT_THE_LOGIN = setOf(HttpStatusCode.Unauthorized.value, HttpStatusCode.Forbidden.value)
private const val LOGGED_CHARS = 300
