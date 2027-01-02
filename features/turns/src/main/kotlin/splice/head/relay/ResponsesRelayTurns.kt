// NEW: gateway Responses. A client that speaks OpenAI Responses asks the gateway for a model whose provider's upstream
// speaks Responses too. Its request is not a turn the pipeline builds: it is already in the upstream's shape, so it
// goes on as it came (Provider.responsesRelay) and the upstream's stream is the answer (ResponsesStreamPipe).
//
// It is still a request on this provider's login, and it is sent by the sender every turn of the provider is sent by
// (UpstreamClient.post: the login lookup, the one token exchange on a 401, the retries before any byte, the cooldowns).
// So it takes what a turn takes before it is sent (a place in the provider's inflight gate, the spend budget's answer,
// a login from the pool for its conversation) and leaves what a turn leaves after (the plan windows its reply's
// headers carry, a Requests row, the hour's and the day's spend).
//
// What it does not have is a turn's life after the first byte: no hold, no move to another login, no continuation.
// The client that asked is the one that retries, and it is told what happened in the shape it reads.
package splice.head.relay

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.RequestFeature
import splice.core.failure.StoppedBy
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.perf.TurnPerf
import splice.core.util.JsonScalars
import splice.core.weights.ModelPin
import splice.head.GatewayTurn
import splice.head.HeadDeps
import splice.head.RelayHeaders
import splice.head.admission.AdmissionWindow
import splice.head.usage.TurnProviderAnswers
import splice.http.ClientConnectionClose
import splice.upstream.ClientFrameEmitted
import splice.upstream.Provider
import splice.upstream.ResponsesRelay
import splice.upstream.credentials.Selection
import splice.upstream.retry.InflightGate
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostLimits
import splice.upstream.transport.PostObservers
import splice.upstream.transport.PostRecovery
import splice.upstream.transport.UpstreamPost

/** The Responses requests the gateway relays to [provider], whose upstream takes them as [relay] says. */
internal class ResponsesRelayTurns(
    private val provider: Provider,
    private val relay: ResponsesRelay,
    private val deps: HeadDeps,
    private val window: AdmissionWindow,
    voice: HeadVoice,
) {
    private val answers = RelayAnswers(provider, deps, voice)
    private val books = RelayBooks(deps)
    private val pipe = ResponsesStreamPipe(relay)

    /** [turn] sent on and answered into [call]. The door proved the caller and chose this provider for the model. */
    suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        val perf = TurnPerf(clock = deps.seams.clock)
        val request = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, turn.body.decodeToString())
        val model = JsonScalars.str(request, RELAYED_REQUEST_MODEL).orEmpty()
        val run = RelayRun(model, request?.let(relay::session), perf)
        val pinned = pinRefusal(call)
        try {
            when {
                request == null -> {
                    val unread = Decline.BadBody(turn.body.size.toLong(), null)
                    answers.refuse(call, run, FailureCause.Splice.Declined(unread), OutcomeTag.REFUSED)
                }
                pinned != null -> answers.refuse(call, run, pinned, OutcomeTag.REFUSED)
                else -> gated(call, RelayedAsk(turn, request), run)
            }
        } finally {
            withContext(NonCancellable) { books.record(run) }
        }
    }

    /** Why a request that names its weights (docs/specs/server-mode.md, Named weights) is refused before it is sent.
     *  A relayed answer is the upstream's own bytes, and nothing here reads a stamp out of them before they go on,
     *  so no provider's answer on this route can prove the weights a request names. */
    private fun pinRefusal(call: ApplicationCall): FailureCause.Splice.Declined? {
        val what = when (RelayHeaders.pin(call)) {
            ModelPin.None -> return null
            ModelPin.Malformed -> RequestFeature.WEIGHTS_DIGEST
            is ModelPin.Pinned -> RequestFeature.NAMED_WEIGHTS
        }
        return FailureCause.Splice.Declined(Decline.Untranslatable(what))
    }

    private suspend fun gated(call: ApplicationCall, asked: RelayedAsk, run: RelayRun) {
        val gate = deps.traffic.gate
        val slot = when (val admission = gate.acquire(run.session)) {
            is InflightGate.Admission.Acquired -> admission.slot
            InflightGate.Admission.AtCapacity -> {
                val full = FailureCause.Splice.AtCapacity(gate.snapshot().limit)
                return answers.refuse(call, run, full, OutcomeTag.AT_CAPACITY)
            }
        }
        try {
            slot.describe(run.model, compact = false, session = run.session)
            admitted(call, asked, run)
        } finally {
            withContext(NonCancellable) { slot.release() }
        }
    }

    /** A request that waited in the gate's queue while the provider began to stop is not sent: the upstream request
     *  would be cut by the stop, so the client is told to ask again and reaches the next daemon. */
    private suspend fun admitted(call: ApplicationCall, asked: RelayedAsk, run: RelayRun) {
        if (!window.isOpen) {
            val stopping = FailureCause.Splice.Stopped(StoppedBy.HEAD_STOPPING)
            return answers.refuse(call, run, stopping, OutcomeTag.RESTARTED)
        }
        deps.quotaBundle.budget.admit()?.let { block ->
            val over = FailureCause.Splice.Declined(Decline.Budget(block.limit, block.resetsAt))
            return answers.refuse(call, run, over, OutcomeTag.BUDGET_BLOCKED)
        }
        // The gateway's requests run on the logins splice holds, as its turns do.
        val choosing = deps.quotaBundle.activePool?.awaitingEvidence?.only(deps.traffic.held::held)
        when (val selection = choosing?.select(run.session, model = run.model)) {
            null -> Unit
            is Selection.Chosen -> run.account = selection.account
            is Selection.Exhausted -> return answers.noLogin(call, run, selection)
        }
        try {
            watched(call, asked, run)
        } finally {
            run.account?.releaseCredentialProbe()
        }
    }

    /** The send, ended the moment the client's connection closes: a request whose client has gone is hung up on at
     *  the upstream, which stops working on an answer nobody reads, and gives its place in the gate back.
     *
     *  A client may close its connection as soon as it has read the response's last event. That request was
     *  answered and is recorded as one, and the upstream is hung up on all the same: one that keeps its socket open
     *  after its last event would otherwise hold the place in the gate until a read timed out. */
    private suspend fun watched(call: ApplicationCall, asked: RelayedAsk, run: RelayRun) {
        coroutineScope {
            val sending = launch { send(call, asked, run) }
            val gone = launch {
                ClientConnectionClose.await(call)
                if (run.outcome == null) {
                    if (run.ended == null) run.clientLeft = true
                    sending.cancel()
                }
            }
            sending.join()
            gone.cancel()
        }
        if (run.outcome == null && run.ended != null) answers.delivered(run)
    }

    private suspend fun send(call: ApplicationCall, asked: RelayedAsk, run: RelayRun) {
        val (turn, request) = asked
        val login = run.account?.account
        val sender = login?.auth ?: provider.auth
        val heard = TurnProviderAnswers(deps.stores.usageStore, sender, provider.auth)
        val headers = RelayedHeaders(provider, relay, login?.extraHeaders)
        val withheld = turn.withheldHeaders
        val context = PostContext(
            url = provider.upstreamUrl,
            auth = sender,
            extraHeaders = { creds ->
                headers.of(call, creds, withheld).also { sent ->
                    val carrier = (creds as? Credentials.ApiKey)?.header
                    heard.sent(CredentialKey.fromHeaders(CredentialKey.headers(creds, sent), carrier))
                }
            },
            replies = provider.replies,
            recovery = PostRecovery(clientFrameEmitted = ClientFrameEmitted { run.started }),
            limits = PostLimits(rateLimitCooldown = login?.cooldown, model = run.model),
            observers = PostObservers(perf = run.perf),
        )
        context.providerAnswerObserver = heard
        val quota = deps.turnQuota.forSession(run.session, run.account)
        val posted = deps.traffic.upstream.post(context, relay.body(request)) { reply ->
            deps.stores.usageStore.persistRateLimit { name -> reply.header(name) }
            quota?.let(reply::observeQuota)
            pipe.pipe(call, reply, run)
        }
        when (posted) {
            is UpstreamPost.Delivered -> answers.delivered(run)
            is UpstreamPost.Refused -> answers.ended(call, run, posted.failure)
            is UpstreamPost.Ended -> answers.ended(call, run, posted.ending)
            UpstreamPost.TurnWaitExhausted -> answers.ended(call, run, null)
        }
    }
}

/** The gateway's turn and the request its body is. */
private data class RelayedAsk(val turn: GatewayTurn, val request: JsonObject)

private const val RELAYED_REQUEST_MODEL = "model"
