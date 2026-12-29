// What the UpstreamClient retry suites share: a login, a wait that is recorded, and a client that posts once.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.upstream.Waiter
import splice.upstream.failure.Replies
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

internal val fakeAuth = object : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials? = Credentials.ApiKey("k", "x-api-key", "")
    override suspend fun refresh(): Credentials? = null
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake", emptyMap())
}

/** HD-19: the Waiter seam as a recorder: every wait the turn's retry steps asked for, in order, each returning
 *  instantly. The shipped schedule runs and the wait it asked for is the assertion, so no test re-derives the
 *  schedule's arithmetic or spends its time. */
internal class RecordingWaiter : Waiter {
    val waits = mutableListOf<Long>()

    override suspend fun wait(ms: Long) {
        waits.add(ms)
    }
}

/** A client that takes RetryEngine's steps as shipped: only the wait is faked, and recorded. */
internal fun clientOver(
    engine: MockEngine,
    waiter: RecordingWaiter = RecordingWaiter(),
    clock: () -> Long = System::currentTimeMillis,
) = UpstreamClient(
    totalTimeoutMs = 5_000,
    client = HttpClient(engine),
    pacing = RetryPacing(waiter = waiter),
    clock = clock,
)

internal suspend fun postOnce(client: UpstreamClient): String = client.posted(
    PostContext(
        url = "https://api.example.test/v1",
        auth = fakeAuth,
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiReplies),
        recovery = PostRecovery(clientFrameEmitted = { false }),
    ),
    "{}",
) { "ok" }
