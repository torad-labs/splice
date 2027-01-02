// PORT-OF: splice/gateway/head/HeadServer.kt (handleCountTokens, TOKEN_ESTIMATE_BYTES) @ 1caedd6 —
// invariants unchanged: the NAMED CHANGE from the Node port — count_tokens is a purely LOCAL
// estimate that never becomes a quota-burning turn, takes NO turn-gate slot, and stays bounded by
// the fast-fail materialization lease plus maxRequestBytes. Split out (HD-24), deliberately NOT
// merged into HeadAdmission: it is not a turn, and that is the point.
// The estimate counts what splice adds to the request before it sends it too (GatewayAdds; docs/specs/harness.md,
// decision 15): still local, and nothing is called or held for it.
package splice.head

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.client.SESSION_HEADER
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.RequestFeature
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.PromptTokenEstimate
import splice.core.util.JsonWire
import splice.core.weights.ModelPin
import splice.head.admission.AdmissionGate
import splice.head.admission.AdmissionResponses
import splice.head.admission.Materializing
import splice.head.turn.Materialized
import splice.upstream.Provider

internal class CountTokens(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val admission: AdmissionGate,
    private val bodyReader: RequestBodyReader,
    private val bodyParse: AnthropicBodyParse,
    private val responses: AdmissionResponses,
    private val others: OtherHeads? = null,
) {
    private val clientWindow = ClientWindowWitness(deps.stores.clientWindows)

    /** What splice adds to a request before it sends it, which the estimate counts beside the client's own bytes. */
    private val adds = GatewayAdds(deps.seams.session.harness, deps.seams.session.sessionProject)

    suspend fun handleCountTokens(call: ApplicationCall) {
        // NO turn-gate slot here: count_tokens is a purely LOCAL estimate (no upstream stream),
        // and queueing it on maxInflight let a saturated head stall or 529 Claude Code's
        // pre-flight sizing for minutes (review 2026-07-22). Memory stays bounded by the
        // materialization gate (fastFail: contention 529s instead of queueing, so a count_tokens
        // flood cannot camp the shared heap budget) plus the maxRequestBytes cap.
        // An estimate is splice's own, so it can answer no call that names its weights.
        if (RelayHeaders.pin(call) != ModelPin.None) {
            val unproven = Decline.Untranslatable(RequestFeature.NAMED_WEIGHTS)
            return responses.respondRefusal(call, FailureCause.Splice.Declined(unproven))
        }
        var readBytes = 0L
        // door-default, decision 9: a count of another head's model is that head's, scaled as its turns are.
        var other: OtherAnswer? = null
        val prepared = admission.materializeBodyOrRespond(call, Materializing(fastFail = true)) {
            when (val read = GatewayBody.read(call, deps.policy.maxRequestBytes(), bodyReader)) {
                // The 413 is the gate's to write, so the cap travels back as the case it is.
                is BodyRead.TooLarge -> Materialized.TooLarge(read.limit)
                is BodyRead.Received -> {
                    readBytes = read.body.bytes.toLong()
                    Materialized.Done(
                        bodyParse.parse(read.body.text, GatewayTurns.of(call)?.read?.request).map { body ->
                            val ask = counted(call, body)
                            other = others?.claim(ask)
                            val added = if (other == null) adds.bytes(call, body, ask.session, named(ask)) else 0L
                            scaled(call, ask, PromptTokenEstimate.forRequest(readBytes + added, body.typed))
                        },
                    )
                }
            }
        } ?: return
        // Both success and invalid-body replies publish only after materialization returned its loan.
        val estimate = prepared.getOrNull()
        if (estimate == null) {
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            val unread = Decline.BadBody(readBytes, declared)
            responses.respondRefusal(call, FailureCause.Splice.Declined(unread))
            return
        }
        other?.let { return it.answer(call) }
        // Unicode-safe: UTF-8 bytes / 3 includes structural/tool overhead; images and documents count flat, not by base64 length.
        deps.log("[${provider.key}] count_tokens estimate=$estimate (local; no upstream turn)\n")
        call.respondText(
            JsonWire.string(buildJsonObject { put("input_tokens", estimate) }),
            ContentType.Application.Json,
        )
    }

    /** The model [ask] names as the head's catalog spells it, which a capability's rule reads. */
    private fun named(ask: OtherAsk): String = provider.catalog.stripSuffixes(ask.model)

    private fun scaled(call: ApplicationCall, ask: OtherAsk, estimate: Long): Long {
        return clientWindow.sizing(call, provider.catalog, ask.model, ask.session).scale(estimate)
    }

    /** [body], a `count_tokens` of [call]'s, as another head is asked to count it. */
    private fun counted(call: ApplicationCall, body: AnthropicTurnBody): OtherAsk {
        val intent = GatewayTurns.of(call)?.read?.intent
        val session = if (intent == null) {
            body.sessionId ?: call.request.headers[SESSION_HEADER]?.takeIf(String::isNotBlank)
        } else {
            intent.session
        }
        return OtherAsk(body.typed.model, body.raw, session, counting = true)
    }
}
