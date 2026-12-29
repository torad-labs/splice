// NEW: one WebSocket send binds its actual credential before the event consumer can observe its answer.
// An answer ends that credential's hold, as an HTTP answer does: claudex's turns ride the websocket, and on Oct 25
// its plan hold outlived the turns ChatGPT answered again until an HTTP request at 01:46 CT ended it.
package splice.head.transport

import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import splice.core.auth.AuthProvider
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.util.WallClock
import splice.head.turn.TurnDrive
import splice.upstream.Provider
import splice.upstream.RoundBody
import splice.upstream.WsRequestRunner
import splice.upstream.WsRound
import splice.upstream.WsRoundRunner
import splice.upstream.failure.FailureEventMask
import splice.upstream.failure.ForeignCredential
import splice.upstream.retry.RateLimitCooldown

/** A real response.created or failure frame, without invented HTTP metadata. */
internal fun interface StreamAnswerObserver {
    fun observed(accepted: Boolean, at: Long, sender: AuthProvider, credentialKey: String?)
}

/** A consumer can report acceptance without seeing a credential, owner or private carrier key. */
internal fun interface WsRoundAnswer {
    fun observed(accepted: Boolean)
}

internal data class WsAcquiredRound(val round: WsRound, val answer: WsRoundAnswer)

/** The hold of the credential a send carries, as an HTTP send resolves it from its headers; null when none is known. */
internal fun interface CredentialHolds {
    fun forHeaders(headers: Map<String, String>, declaredCarrier: String?): RateLimitCooldown?
}

/** Captures one send, never a mutable head-wide current credential. */
internal class WsRoundAcquire(
    private val provider: Provider,
    private val answers: StreamAnswerObserver,
    private val clock: WallClock,
    private val holds: CredentialHolds,
) {
    suspend fun acquire(runner: WsRoundRunner, drive: TurnDrive, body: RoundBody): WsAcquiredRound? {
        val sender = drive.account?.account?.auth ?: provider.auth
        val credentials = sender.credentials() ?: return null
        val carrier = (credentials as? Credentials.ApiKey)?.header
        val sent = CredentialKey.headers(credentials, drive.turnHeaders)
        val key = CredentialKey.fromHeaders(sent, carrier)
        // Taken before the send, as an HTTP send takes it, so a refusal learned after posting outlives this answer.
        val receipt = (drive.account?.account?.cooldown ?: holds.forHeaders(sent, carrier))
            ?.acceptance(drive.meta.route.upstreamModel)
        val answer = WsRoundAnswer { accepted ->
            answers.observed(accepted, clock(), sender, key)
            if (accepted) receipt?.invoke()
        }
        val postedAtMs = drive.perf.elapsedMs()
        val round = send(runner, drive, body, credentials) ?: return null
        drive.observeAccount(key)
        val mask = FailureEventMask(ForeignCredential.sentKey(credentials))
        val events = UpstreamEventTiming(drive.perf, postedAtMs).observe(round.events)
        return WsAcquiredRound(round.copy(events = events.map { event -> mask.masked(event) }), answer)
    }

    /** A tree goes to a runner that reads trees as that tree; text is rendered only for a runner that reads text. */
    private suspend fun send(
        runner: WsRoundRunner,
        drive: TurnDrive,
        body: RoundBody,
        credentials: Credentials,
    ): WsRound? {
        val request = (body as? RoundBody.Tree)?.element as? JsonObject
        return if (request != null && runner is WsRequestRunner) {
            runner.attempt(request, drive.meta, drive.turnHeaders, credentials, drive.perf)
        } else {
            runner.attempt(body.text, drive.meta, drive.turnHeaders, credentials, drive.perf)
        }
    }
}
