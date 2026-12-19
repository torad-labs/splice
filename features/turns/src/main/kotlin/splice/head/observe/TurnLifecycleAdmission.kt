// NEW: generic per-request lifecycle observation for modes on splice's own local terminal door. Remote, relayed,
// desktop and direct-head turns are never observed here; a mode sees only this daemon's local launched sessions.
package splice.head.observe

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.TERMINAL_DOOR
import splice.core.turn.TurnLifecycleIdentity
import splice.core.turn.TurnLifecycleKind
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.head.GatewayTurns

private val lifecycleBodySession = AttributeKey<String>("splice.lifecycle.body-session")

internal class TurnLifecycleAdmission {
    private val loopback = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

    /** Record the session the parsed request body named; absent when the body named none. */
    fun parsed(call: ApplicationCall, session: String?) {
        if (session != null) call.attributes.put(lifecycleBodySession, session)
    }

    fun begin(
        call: ApplicationCall,
        source: TurnLifecycleSource,
        head: String,
        model: String?,
        sessionId: String?,
    ): TurnLifecycleObserver? {
        val gateway = GatewayTurns.of(call) ?: return null
        val body = call.attributes.getOrNull(lifecycleBodySession)
        val eligible = gateway.door == TERMINAL_DOOR && gateway.listener.servedTurn == null &&
            local(call) && body != null && sessionId == body
        if (!eligible) return null
        val raw = call.request.headers
        val headers = raw.entries().filter { LocalLaunchHeaders.lifecycleHeader(it.key) }
            .associate { it.key to it.value }
        val owner = raw.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull()
        return source.begin(
            TurnLifecycleStart(
                identity = TurnLifecycleIdentity(
                    sessionId = sessionId,
                    launchOwner = owner,
                    head = head.takeIf(String::isNotEmpty),
                    caller = "door",
                    model = model,
                ),
                kind = TurnLifecycleKind.MESSAGES,
                headers = headers,
            ),
        )
    }

    private fun local(call: ApplicationCall): Boolean {
        val peer = call.request.local.remoteAddress
        val headers = call.request.headers
        if (headers.contains("Forwarded") || headers.contains("X-Forwarded-For")) return false
        return peer in loopback
    }
}
