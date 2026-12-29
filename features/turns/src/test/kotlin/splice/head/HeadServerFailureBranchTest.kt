// NEW: the last uncovered arms of TurnDriver.emitFailure, plus the inbound body-read timeout —
// the honest-error fallbacks nothing ever reached. The other four emitFailure arms (UpstreamFailed,
// StreamTornBeforeClient/IOException, SseFrameTooLarge, and the classified zero-event path)
// are pinned by HeadServerIntegrationTest and HeadServerReviewTest; these are the two that were not,
// and a fallback that has never run is exactly the one that escapes as a truncated HTTP 200 the day
// it is finally needed.
//
// A SIBLING class rather than more cases on HeadServerIntegrationTest: that class is at detekt's
// LargeClass ceiling (400 lines), and every case here needs its own ISOLATED head anyway — an auth
// that holds no credential, a provider that throws, a head whose inbound read timeout is 300ms.
// Same build-a-head-per-test idiom as HeadServerReviewTest.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLParserException
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.FailureCause
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.RequestFacts
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.compact.ShadowClassifier
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** The slow-loris case's own bound. MEASURED, not guessed (2026-08-28): that post returns after
 *  15.1s, not the 300ms readTimeoutMs it asserts on — the server answers 408 quickly, but CIO does
 *  not surface the response while the outbound writeTo coroutine is still suspended, so what
 *  actually unblocks the call is the CIO endpoint's own ~15s requestTimeout default giving up on
 *  the write. 30s is 2x that, wide enough never to race the behaviour under test and still finite. */
private const val TIMEOUT_TEST_BOUND_MS = 30_000L

/** Holds a credential and can refresh it — the ordinary case, here only so the throwing-provider
 *  test fails for its own reason and not for a missing credential. */
private class BranchFakeAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-branch", "acct-branch")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** No credential and nothing to refresh — the shape that raises [splice.upstream.transport.UpstreamAuthMissing]
 *  inside the transport, before any upstream request is attempted. */
private class CredentiallessAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials? = null
    override suspend fun refresh(): Credentials? = null
    override suspend fun describe(): AuthDescription = AuthDescription(false, "fake")
}

/** A provider whose per-turn header build throws a plain RuntimeException that is neither IllegalArgument nor
 *  IllegalState — the "internal gateway bug" class the last arm of TurnDriver.emitFailure exists for. The turn
 *  boundary captures every RuntimeException, so an unforeseen ClassCast or UnsupportedOperation still ends in an
 *  error frame and a perf row (issue 400) rather than a truncated 200. */
private class ThrowingProvider(delegate: Provider) : Provider by delegate {
    override fun extraHeaders(creds: Credentials): Map<String, String> =
        throw ClassCastException("synthetic gateway bug")
}

/** The shape the real bugs have: a SUBCLASS of the base the turn boundary converts. Ktor's
 *  io.ktor.http.URLParserException extends IllegalStateException and kotlinx.serialization's
 *  SerializationException extends IllegalArgumentException — both named in emitFailure's comment —
 *  so the `unexpected` turn line has to survive one level of subclassing to stay useful. */
private class SyntheticUrlParseException(message: String) : IllegalStateException(message)

private class SubclassThrowingProvider(delegate: Provider) : Provider by delegate {
    override fun extraHeaders(creds: Credentials): Map<String, String> =
        throw SyntheticUrlParseException("synthetic bad base_url")
}

/** V4-81: the CONFIG-PARSE case, thrown as the REAL type rather than a stand-in. `SyntheticUrlParseException`
 *  above exists to prove the log line survives subclassing; this one exists to prove the arm's
 *  PERMANENCE decision, and that decision is a type test — so a stand-in would be testing the
 *  stand-in. io.ktor.http.URLParserException is public and takes (message, cause), so the real
 *  shape is constructible here. */
private class ConfigParseThrowingProvider(delegate: Provider) : Provider by delegate {
    override fun extraHeaders(creds: Credentials): Map<String, String> =
        throw URLParserException("Fail to parse url: not-a-url", IllegalArgumentException("not-a-url"))
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerFailureBranchTest {

    private val mock = MockChatGptUpstream()
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private val logs = mutableListOf<String>()
    private lateinit var tmp: Path

    private val catalog = ModelCatalog(
        discoveryPrefix = "claude-codex--",
        models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
        defaultContextWindow = 272_000,
    )

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        tmp = tempDir
    }

    @AfterAll
    fun tearDown() {
        client.close()
        mock.stop()
    }

    /** Heads built so far: each one's store files are keyed by it, since the port it binds (0, so
     *  the OS assigns one with no lease-then-bind window) is not known until it starts. */
    private var built = 0

    /** The perf JSONL of the head built last: the row each test reads for the turn's outcome. */
    private fun perfFile(): Path = tmp.resolve("perf-$built.jsonl")

    /** That head's row carrying [tag], once it has landed. */
    private fun outcomeRow(tag: String): String? = awaitPerfRow(perfFile()) { it.contains("\"outcome\":\"$tag\"") }

    private fun buildHead(
        auth: RefreshableAuthProvider,
        wrap: (Provider) -> Provider = { it },
        readTimeoutMs: Long = defaultRequestReadTimeoutMs,
    ): HeadServer {
        val provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "claudex"),
                catalog = catalog,
                pinnedModel = "gpt-5.6-sol",
                auth = auth,
                locations = ProviderLocations(baseUrl = mock.baseUrl),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
                loginCommand = "claudex login",
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        )
        return HeadServer(
            provider = wrap(provider),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                log = { logs.add(it) },
            ).copy(
                policy = HeadDeps.HeadPolicy(requestReadTimeoutMs = { readTimeoutMs }),
            ).copy(
                // This rig keys its store files per head AND captures the shadow classifier's own log
                // into the same sink the assertions read, so neither can come from the default.
                stores = headStores(tmp, suffix = "-${++built}")
                    .copy(shadow = ShadowClassifier(log = { logs.add(it) })),
            ),
        )
    }

    /** The whole answer to this rig's one-message turn: a failure the client is told by status (failure-handling
     *  slice 4's P family) carries it, where an in-band ending answers 200 and says it in a frame. */
    private suspend fun answered(headPort: Int, scenario: String): HttpResponse =
        client.post("http://127.0.0.1:$headPort/v1/messages") {
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":8000,
                    "system":"You are a test. SCENARIO:$scenario",
                    "messages":[{"role":"user","content":"go"}]}""",
            )
        }

    private suspend fun turn(headPort: Int, scenario: String): String =
        client.post("http://127.0.0.1:$headPort/v1/messages") {
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":8000,
                    "system":"You are a test. SCENARIO:$scenario",
                    "messages":[{"role":"user","content":"go"}]}""",
            )
        }.bodyAsText()

    /** The line [head]'s voice ends this rig's one-message turn with for [cause], before content reached the client
     *  (failure-handling slice 2: the client reads the head's line for the cause, never a surface's own words). */
    private fun lineBeforeContent(head: HeadServer, cause: FailureCause): String =
        head.voice.turn(RequestFacts(compaction = false, firstExchange = true))
            .ending(cause, Position(Moment.COMMITTED, streamBegan = false)).text

    /** The words of the error event in [sse], or null when it has none. */
    private fun errorWords(sse: String): String? = sse.lineSequence()
        .dropWhile { it != "event: error" }
        .drop(1)
        .firstOrNull()
        ?.removePrefix("data: ")
        ?.let { Json.parseToJsonElement(it).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }

    /** Failure-handling slice 4, replacing `a head with no credential emits an authentication error carrying the
     *  login hint`: a login splice holds and does not have is a permanent ending, so the turn is refused by status
     *  before any 200 is committed — 403 permission_error, which 2.1.310 does not send again (record http-403) —
     *  and the line still names the command that signs the head in. */
    @Test
    fun `a head with no credential refuses the turn with its login hint`() = runBlocking {
        val head = buildHead(CredentiallessAuth())
        head.start()
        val headPort = head.port
        awaitListening(headPort)
        try {
            val upstreamBefore = mock.upstreamBodies.size
            val response = answered(headPort, "basic")
            val sse = response.bodyAsText()
            assertEquals(403, response.status.value, sse)
            assertEquals("false", response.headers["x-should-retry"], sse)
            assertTrue(sse.contains("permission_error"), sse)
            val line = lineBeforeContent(head, FailureCause.Splice.NoLogin("claudex login"))
            assertTrue(sse.contains(line), sse)
            assertTrue("Run claudex login" in line, "the line names the command that signs the head in: $line")
            assertFalse(sse.contains("event: message_stop"), "never a clean stop after failure: $sse")
            // The credential is resolved BEFORE the request is built, so nothing reached upstream.
            assertEquals(upstreamBefore, mock.upstreamBodies.size)
            assertTrue(
                outcomeRow("error:auth-missing") != null,
                "expected the error:auth-missing perf row in: ${perfRows(perfFile())}",
            )
        } finally {
            head.stop()
        }
    }

    @Test
    fun `an internal gateway bug emits one honest error, not a truncated 200`() = runBlocking {
        val head = buildHead(BranchFakeAuth(), wrap = { ThrowingProvider(it) })
        head.start()
        val headPort = head.port
        awaitListening(headPort)
        try {
            val sse = turn(headPort, "basic")
            assertTrue(sse.contains("event: error"), "expected an error event in: $sse")
            // V4-81: THE GENERIC ARM STAYS RETRYABLE, and this cell is the one that says so. The
            // orchestrator's ruling narrowed permanence here to the config-parse case alone: the
            // operator law (V4-62) is retry on any error, and a generic RuntimeException at the turn
            // boundary is exactly the class where a transient internal fault must come back on its
            // own. So an arbitrary gateway bug keeps the V4-78 relabel — pre-content, nothing read,
            // wired as the one in-band error Claude Code retries.
            //
            // The config-parse case has its own cell below, on a REAL URLParserException.
            assertTrue(sse.contains("\"type\":\"overloaded_error\""), sse)
            assertFalse(sse.contains("\"type\":\"api_error\""), "the client-terminal type must not ride: $sse")
            assertEquals(lineBeforeContent(head, FailureCause.Splice.Internal(escaped = true)), errorWords(sse), sse)
            assertFalse(sse.contains("event: message_stop"), "never a clean stop after failure: $sse")
            assertTrue(
                outcomeRow("error:unexpected") != null,
                "expected the error:unexpected perf row in: ${perfRows(perfFile())}",
            )
        } finally {
            head.stop()
        }
    }

    // V4-81: THE ONE PERMANENT CASE IN THIS SURFACE, on the REAL Ktor type.
    //
    // The arm above is retryable; this is the exception, and it is narrow on purpose. An
    // unparseable base_url is a property of STATIC CONFIGURATION, not of any response, so the same
    // broken config throws it identically on every re-send — which makes advertising it as
    // transient a bill rather than a heal (up to 300 client re-sends at six upstream attempts
    // each, with RetryPolicy arming a cooldown only for RATE_LIMITED). It keeps api_error and the
    // client ends the session on the honest verdict.
    //
    // MUTATION PROOF (recorded in the ledger): change `e is URLParserException` to `false` at
    // TurnEnding.kt and THIS cell goes red BY NAME while the generic-arm cell above stays green —
    // so the two cells pin the two halves of the narrowing, not one shared behaviour.
    //
    // The words are the head's line for the cause, written from the answer (failure-handling slice 2).
    //
    // Failure-handling slice 4, replacing `an unparseable base_url is permanent and keeps its api_error`: the
    // narrowing above now decides the FAMILY, so the turn is refused by status before any 200 is committed — a 400
    // invalid_request_error with x-should-retry false, which the record shows 2.1.310 does not send again — instead
    // of an in-band api_error it re-sent 7 times in 12 (http-400-should-retry-false, V4-81's measurement).
    @Test
    fun `an unparseable base_url is permanent and stops the turn`() = runBlocking {
        val head = buildHead(BranchFakeAuth(), wrap = { ConfigParseThrowingProvider(it) })
        head.start()
        val headPort = head.port
        awaitListening(headPort)
        val before = logs.size
        try {
            val response = answered(headPort, "basic")
            val sse = response.bodyAsText()
            assertEquals(400, response.status.value, sse)
            assertEquals("false", response.headers["x-should-retry"], sse)
            assertTrue(sse.contains("\"type\":\"invalid_request_error\""), sse)
            assertFalse(
                sse.contains("\"type\":\"overloaded_error\""),
                "a config failure a retry cannot change must not be sold as transient: $sse",
            )
            val permanent = FailureCause.Splice.Internal(escaped = true, permanent = true)
            assertTrue(sse.contains(lineBeforeContent(head, permanent)), sse)
            assertFalse(sse.contains("event: message_stop"), "never a clean stop after failure: $sse")
            // Same accounting as every other surface: the real class is still what the journal
            // names, and the perf row still lands — permanence changed the WIRE TYPE only.
            assertTrue(
                outcomeRow("error:unexpected") != null,
                "expected the error:unexpected perf row in: ${perfRows(perfFile())}",
            )
            val scoped = logs.drop(before)
            assertTrue(
                scoped.any { it.contains("URLParserException") },
                "the journal must still name the throwing class in: $scoped",
            )
        } finally {
            head.stop()
        }
    }

    // HD-18 review: the operator-facing `unexpected` line must name the class that identifies the
    // BUG SOURCE, which is the runtime class, not the base class the boundary happens to convert.
    // A `when` over IllegalArgumentException/IllegalStateException is total but it is a COARSENING:
    // it turns "URLParserException Fail to parse url" into "IllegalStateException Fail to parse
    // url" and erases the only token that says where to look. The message itself is withheld, since it
    // may quote a header or a body; the line it was thrown from takes its place.
    @Test
    fun `the unexpected turn line names the throwing class, not the base the boundary converts`() = runBlocking {
        val head = buildHead(BranchFakeAuth(), wrap = { SubclassThrowingProvider(it) })
        head.start()
        val headPort = head.port
        awaitListening(headPort)
        val before = logs.size
        try {
            turn(headPort, "basic")
            val scoped = logs.drop(before)
            val errLines = scoped.filter { it.contains("turn ERROR unexpected") }.joinToString("\n")
            assertTrue(
                errLines.contains("SyntheticUrlParseException"),
                "the subclass that identifies the bug source must survive, was: $errLines",
            )
            assertTrue(
                errLines.contains("HeadServerFailureBranchTest.kt:"),
                "the place it was thrown must stand beside it, was: $errLines",
            )
        } finally {
            head.stop()
        }
    }

    // The inbound read timeout: a client that announces a body and then stops sending must be
    // answered and released, not left holding a materialization permit. runBlocking, not runTest —
    // the 408 is decided by a real `withTimeout` on the server's own dispatcher, and virtual time
    // would skip straight past it.
    @Test
    fun `a request body that never finishes is answered with 408, not held open`() = runBlocking {
        val head = buildHead(BranchFakeAuth(), readTimeoutMs = 300)
        head.start()
        val headPort = head.port
        awaitListening(headPort)
        val stalled = CompletableDeferred<Unit>()
        try {
            // The bound is on the TEST, independent of the head's own 300ms readTimeoutMs, and it is
            // not belt-and-braces: the only thing that ever completes `stalled` is the finally below,
            // which runs AFTER client.post returns, so the call has to come back on its own. It does
            // — but via the CIO endpoint's ~15s requestTimeout abandoning the write, NOT because the
            // 408 is surfaced while writeTo is suspended (see TIMEOUT_TEST_BOUND_MS: measured 15.1s).
            // That is an engine DEFAULT, so a Ktor bump that raises or removes it leaves post never
            // returning and this test HANGING, wedging a CI runner instead of going red. A passing
            // test whose failure mode is a hang is the same gate-that-cannot-fail-honestly this repo
            // refuses elsewhere; the bound makes it a readable failure (review 2026-08-28, PR 99).
            val response = withTimeout(TIMEOUT_TEST_BOUND_MS) {
                client.post("http://127.0.0.1:$headPort/v1/messages") {
                    header("Content-Type", "application/json")
                    setBody(
                        object : OutgoingContent.WriteChannelContent() {
                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                channel.writeStringUtf8("""{"model":"claude-codex--gpt-5.6-sol",""")
                                channel.flush()
                                stalled.await() // the slow-loris shape: a body that never completes
                            }
                        },
                    )
                }
            }
            assertEquals(408, response.status.value)
            val body = response.bodyAsText()
            // Failure-handling slice 4: the record shows 2.1.310 sends a 408 again by itself (http-408), so the
            // line says so instead of asking the person to.
            val said = "[splice] This request took too long to reach splice. Claude Code sends this turn again."
            assertTrue(body.contains(said), body)
            assertTrue(body.contains("invalid_request_error"), body)
        } finally {
            stalled.complete(Unit)
            head.stop()
        }
    }
}
