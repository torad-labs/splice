// PORT-OF: splice/gateway/head/HeadServer.kt (prepareTurn body read, parse and shaping) @ 1caedd6 —
// split from TurnPreparation so body capture, parsing, lifecycle admission and session shaping read
// as their own pre-drive phase.
package splice.head.turn

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.SESSION_HEADER
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.util.Cancellables
import splice.head.AnthropicBodyParse
import splice.head.BodyRead
import splice.head.GatewayBody
import splice.head.GatewayTurns
import splice.head.HeadDeps
import splice.head.OtherAnswer
import splice.head.OtherAsk
import splice.head.OtherHeads
import splice.head.RefusedRequest
import splice.head.RequestBodyReader
import splice.head.observe.TurnLifecycleAdmission
import splice.head.surface.SessionRequest
import splice.head.surface.Shaping
import splice.head.wire.ClientInbound
import splice.upstream.transport.HeaderRedaction

/** The request as it arrived, decoded and shaped, or the answer already decided before the drive. */
internal sealed class DecodedRequest {
    class TooLarge(val limit: Int) : DecodedRequest()

    class Refused(val preparation: Preparation) : DecodedRequest()

    class Relayed(val answer: OtherAnswer) : DecodedRequest()

    class Ready(val shape: Shaping.Accepted, val asked: RefusedRequest) : DecodedRequest()
}

internal class RequestDecoder(
    private val deps: HeadDeps,
    private val bodyReader: RequestBodyReader,
    private val bodyParse: AnthropicBodyParse,
    private val others: OtherHeads? = null,
) {
    private val sessions = SessionRequest(deps.seams.session.policyResolver)
    private val lifecycleAdmission = TurnLifecycleAdmission()

    suspend fun decode(call: ApplicationCall, perf: TurnPerf): DecodedRequest {
        val headerSession = call.request.headers[SESSION_HEADER]?.takeIf(String::isNotBlank)
        deps.seams.clientVersions.observe(headerSession, call.request.headers[HttpHeaders.UserAgent])
        val body = when (val read = GatewayBody.read(call, deps.policy.maxRequestBytes(), bodyReader)) {
            is BodyRead.TooLarge -> return DecodedRequest.TooLarge(read.limit)
            is BodyRead.Received -> read.body
        }
        perf.mark(PerfKeys.RECV)
        perf.setCount(PerfKeys.REQ_BYTES, body.bytes.toLong())
        // Read once as the request arrives: a switch flipped now applies to the next request, never to this one. Taken
        // before the parse, so a body refused as unparseable is in the trace that records its refusal.
        val inbound = deps.stores.captures.trace?.takeIf { it.recording.on }?.let { inbound(call, body.text) }
        val read = GatewayTurns.of(call)?.read
        val parsing = bodyParse.parse(body.text, read?.request)
        val parsed = parsing.getOrNull() ?: return DecodedRequest.Refused(
            RefusedRequest(sessionId = headerSession, inbound = inbound).badBody(
                body.bytes,
                call.request.headers[HttpHeaders.ContentLength] ?: "no content-length",
                parsing.exceptionOrNull(),
            ),
        )
        // The request names its session in metadata.user_id; the header carries the same id and stands in when the body
        // does not (verified on Claude Code 2.1.257, spec 7 identification).
        val intent = read?.intent
        val session = if (intent == null) parsed.sessionId ?: headerSession else intent.session
        lifecycleAdmission.parsed(call, parsed.sessionId?.takeIf { it == session })
        val asked = RefusedRequest(
            parsed.typed.model,
            session,
            parsed.typed.stream,
            inbound,
            launchOwner = call.request.headers[LAUNCH_OWNER_HEADER]?.takeIf(String::isNotBlank),
        )
        return shaped(parsed, asked, intent?.claims ?: listOfNotNull(headerSession))
    }

    private suspend fun shaped(
        parsed: AnthropicTurnBody,
        asked: RefusedRequest,
        claims: List<String>,
    ): DecodedRequest {
        val shape = Cancellables.runCatchingBestEffort {
            sessions.shape(parsed, asked, claims)
        }.getOrElse { return DecodedRequest.Refused(asked.unprepared(it)) }
        return when (shape) {
            is Shaping.Refused -> DecodedRequest.Refused(shape.rejection)
            is Shaping.Accepted -> {
                val received = shape.body
                val other = OtherAsk(received.typed.model, received.raw, asked.sessionId, counting = false)
                // Relay failures belong to the other head, not this head's preparation boundary.
                others?.claim(other)?.let { DecodedRequest.Relayed(it) } ?: DecodedRequest.Ready(shape, asked)
            }
        }
    }

    /** V4-174: the client's request for the trace — method, path, headers with every credential-
     *  class value redacted (HeaderRedaction), and the exact body. */
    private fun inbound(call: ApplicationCall, body: String): ClientInbound = ClientInbound(
        method = call.request.httpMethod.value,
        path = call.request.uri,
        headers = HeaderRedaction.redact(
            call.request.headers.entries().filterNot { LocalLaunchHeaders.privateHeader(it.key) }
                .associate { (k, v) -> k to v.joinToString() },
        ),
        body = body,
    )
}
