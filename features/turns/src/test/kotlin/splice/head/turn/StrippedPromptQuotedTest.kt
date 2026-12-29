// A head's prompt that a project's strip deleted never reached the provider, and the turn's record says so. A person who
// quotes that prompt in their own message does not put it back.
package splice.head.turn

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.ForeignHostLog
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.HeadVoice
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.perf.TurnPerf
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SYSTEM_PROMPT_APPLIED
import splice.core.prompt.SystemPromptLayers
import splice.core.prompt.SystemPromptMode
import splice.core.topology.ProjectConfig
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.dialect.responses.ReasoningSettings
import splice.head.AnthropicBodyParse
import splice.head.ClientAuth
import splice.head.HeadDeps
import splice.head.RequestBodyReader
import splice.head.TestResponsesProvider
import splice.head.admission.AdmissionResponses
import splice.head.compact.SessionProjectLookup
import splice.head.headDeps
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val MODEL = "quoted-model"
private const val PROMPT = "Be terse."

private object QuotedTestAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("token", "account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
}

class StrippedPromptQuotedTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a stripped prompt the person quotes in a message is reported as not applied on the anthropic wire`() =
        reportsNotApplied(PassthroughProvider(tuning(), PassthroughQuirks(providerTag = "test")))

    @Test
    fun `a stripped prompt the person quotes in a message is reported as not applied on the responses wire`() =
        reportsNotApplied(
            TestResponsesProvider(tuning(), ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed")),
        )

    private fun reportsNotApplied(provider: Provider) {
        val root = tmp.resolve("bot")
        val (turn, applied) = prepared(
            provider,
            root,
            SystemPromptLayers(
                HeadSystemPrompt(text = PROMPT, source = "head:test"),
                projects = mapOf(
                    "\"$root\"" to ProjectConfig(
                        systemPrompt = "^Be terse\\.",
                        systemPromptMode = SystemPromptMode.STRIP,
                    ),
                ),
            ),
        )

        assertNull(turn.meta.standingPrompt.text, "the only copy on the wire is the person's own: ${turn.requestBody}")
        assertEquals("head:test append (not applied)+project:$root strip", turn.meta.standingPrompt.source)
        assertEquals(1L, applied, "only the strip changed what the provider reads as its instructions")
    }

    /** One request through a real route and the preparation a head runs, and how many layers it counted as applied. */
    private fun prepared(provider: Provider, cwd: Path, layers: SystemPromptLayers): Pair<BuiltTurn, Long?> {
        val deps = headDeps(
            tmp = tmp,
            upstream = UpstreamClient(totalTimeoutMs = 1_000),
            gate = InflightGate({ 1 }),
            log = {},
            seams = HeadDeps.HeadSeams(session = HeadDeps.SessionSeams(sessionProject = SessionProjectLookup { cwd })),
        ).copy(policy = HeadDeps.HeadPolicy(systemPrompt = layers))
        val responses = AdmissionResponses(HeadVoice("scripted", loginCommand = null))
        val preparation = TurnPreparation(
            provider,
            deps,
            RequestBodyReader(deps.policy.requestReadTimeoutMs),
            AnthropicBodyParse(),
            ClientAuth(deps, responses, ForeignHostLog("the test head", deps.log)),
        )
        val perf = TurnPerf()
        var built: BuiltTurn? = null
        testApplication {
            application {
                routing {
                    post("/v1/messages") {
                        val result = (preparation.prepareTurn(call, perf) as Materialized.Done).value
                        built = (result as Preparation.Ready).built
                        call.respondText("ok")
                    }
                }
            }
            client.post("/v1/messages") {
                header(HttpHeaders.ContentType, "application/json")
                setBody(
                    """{"model":"claude-test--$MODEL","stream":false,"max_tokens":16,"system":"house rules",""" +
                        """"messages":[{"role":"user","content":"What does \"$PROMPT\" mean?"}]}""",
                )
            }
        }
        return checkNotNull(built) to perf.snapshot().counters[SYSTEM_PROMPT_APPLIED]
    }

    private fun tuning() = ProviderTuning(
        name = ProviderName(key = "test", label = "test"),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-test--",
            models = listOf(ModelEntry(MODEL, "Quoted", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
        ),
        pinnedModel = MODEL,
        auth = QuotedTestAuth,
        locations = ProviderLocations(baseUrl = "http://127.0.0.1"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    )
}
