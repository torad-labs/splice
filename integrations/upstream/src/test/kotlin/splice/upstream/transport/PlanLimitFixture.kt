// The client, login and weekly-limit body the plan-limit suites share. Nothing asserts here.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.usage.PlanLimit
import splice.core.util.ElapsedClock
import splice.upstream.Waiter
import splice.upstream.failure.FailedReply

internal const val SIX_DAYS_S = 6L * 24 * 3_600

/** The login of a provider whose 429 body names its spent window. */
internal val bodyReaderAuth = object : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials? = Credentials.ApiKey("k", "x-api-key", "")
    override suspend fun refresh(): Credentials? = null
    override suspend fun describe(): AuthDescription = AuthDescription(true, "body-reader", emptyMap())
}

/** A client whose waits return at once and whose clock stands still, so a hold reads as long as it was set. */
internal fun planLimitClient(engine: MockEngine) = UpstreamClient(
    totalTimeoutMs = 900_000L,
    client = HttpClient(engine),
    pacing = RetryPacing(waiter = Waiter { }),
    clock = ElapsedClock { 0L },
)

/** The body ChatGPT sent on the live weekly limit (Sep 28), reset made relative. */
internal fun liveBody(reset: Long) =
    """{"error":{"type":"usage_limit_reached","plan_type":"pro","resets_at":$reset,""" +
        """"resets_in_seconds":$SIX_DAYS_S,"limit_window_minutes":10080}}"""

/** The weekly window a [liveBody] names, read as codex reads it: only with a reset still ahead. */
internal fun weeklyLimitIn(reply: FailedReply): PlanLimit? =
    Regex(""""resets_at":(\d+)""").find(reply.body)?.groupValues?.get(1)?.toLong()
        ?.takeIf { reply.body.contains("usage_limit_reached") && it > reply.answeredAt.epochSecond }
        ?.let { PlanLimit("seven_day", it) }
