// NEW (CH-3, campaign claude-head): the generic passthrough provider carries NO vendor facts —
// every difference between heads on this dialect is declared data. These tests pin both ends of
// that claim: plugged with Kimi's quirks + identity it reproduces the old KimiProvider exactly,
// and given nothing it emits nothing vendor-specific (the shape the claude head needs).
package splice.dialect.anthropic

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import kotlin.time.Duration.Companion.seconds

private val CATALOG = ModelCatalog(
    discoveryPrefix = "claude-kimi--",
    models = listOf(ModelEntry("k3[1m]", "Kimi K3", contextWindow = 1_048_576)),
    defaultContextWindow = 262_144,
)

private object NoAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey("k", header = "x-api-key", prefix = "")
    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "test")
    override suspend fun refresh(): Credentials = credentials()
}

/** The one passthrough provider as the daemon builds it, given [quirks]. */
internal fun passthroughHead(
    quirks: PassthroughQuirks,
    staticHeaders: Map<String, String> = emptyMap(),
    identityHeaders: () -> Map<String, String> = { emptyMap() },
) = PassthroughProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "kimi", label = "kimi"),
        catalog = CATALOG,
        pinnedModel = "k3[1m]",
        auth = NoAuth,
        locations = ProviderLocations(baseUrl = "https://api.kimi.com/coding"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    ),
    quirks = quirks,
    staticHeaders = staticHeaders,
    identityHeaders = identityHeaders,
)

class PassthroughProviderTest {
    private val creds = Credentials.ApiKey("k", header = "x-api-key", prefix = "")

    // The old KimiProvider hardcoded these; they are TOML now, and the wire must not notice.
    @Test
    fun `kimi's header set is reproduced from declared data alone`() {
        val headers = passthroughHead(
            quirks = KimiProfileFixture().kimi("kimi"),
            staticHeaders = mapOf("anthropic-version" to "2023-06-01", "User-Agent" to "KimiCLI/1.5"),
            identityHeaders = { mapOf("X-Msh-Device-Id" to "dev-1", "X-Msh-Platform" to "linux") },
        ).extraHeaders(creds)

        assertEquals("text/event-stream", headers["Accept"])
        assertEquals("2023-06-01", headers["anthropic-version"])
        assertEquals("KimiCLI/1.5", headers["User-Agent"])
        assertEquals("dev-1", headers["X-Msh-Device-Id"])
        assertEquals("linux", headers["X-Msh-Platform"])
        // Auth is UpstreamClient's job — this dialect never sets Authorization itself, which is
        // what lets kimi ride x-api-key and a client-auth head forward the caller's own credential.
        assertNull(headers["Authorization"])
    }

    @Test
    fun `static headers ride without an identity supplier`() {
        val headers = passthroughHead(
            quirks = PassthroughQuirks(providerTag = "claude-splice"),
            staticHeaders = mapOf("anthropic-version" to "2023-06-01"),
        ).extraHeaders(creds)
        assertEquals(setOf("Accept", "anthropic-version"), headers.keys)
    }

    @Test
    fun `the wrapped picker id is stripped to the upstream model`() {
        val built = passthroughHead(KimiProfileFixture().kimi("kimi")).buildTurn(
            AnthropicParse.parseAnthropicBody(
                """{"model":"claude-kimi--k3[1m]","messages":[{"role":"user","content":"hi"}]}""",
            ),
            compact = false,
            sessionId = null,
        )
        assertEquals("k3", built.requestBody["model"]?.jsonPrimitive?.content)
        assertEquals("k3", built.meta.route.upstreamModel)
        assertEquals("claude-kimi--k3[1m]", built.meta.route.originalModel)
    }

    // DR-27 redo (codex): stripSuffixes computes the id SENT UPSTREAM, and only the valid trailing
    // numeric tier grammar ([<digits><k|m>]) may strip on the production buildTurn path. Three
    // shapes: a non-numeric bracket is preserved, a MALFORMED tier (no closing bracket) is
    // preserved byte-for-byte, and only the valid tier strips. A broadened any-bracket regex, a
    // malformed-tolerant regex, and a [1m]-only regex each red exactly one shape.
    @Test
    fun `only a valid trailing numeric tier strips before the wire`() {
        fun built(id: String) = passthroughHead(PassthroughQuirks(providerTag = "claude-splice")).buildTurn(
            AnthropicParse.parseAnthropicBody(
                """{"model":"$id","messages":[{"role":"user","content":"hi"}]}""",
            ),
            compact = false,
            sessionId = null,
        )

        val preview = built("k3[preview]")
        assertEquals("k3[preview]", preview.requestBody["model"]?.jsonPrimitive?.content)
        assertEquals("k3[preview]", preview.meta.route.upstreamModel, "a non-numeric bracket is not a tier")

        val malformed = built("k3[500k")
        assertEquals("k3[500k", malformed.requestBody["model"]?.jsonPrimitive?.content)
        assertEquals("k3[500k", malformed.meta.route.upstreamModel, "a malformed tier ships byte-for-byte")
        assertEquals("k3[500k", malformed.meta.route.originalModel)

        val valid = built("k3[500k]")
        assertEquals("k3", valid.requestBody["model"]?.jsonPrimitive?.content, "the valid tier strips")
        assertEquals("k3", valid.meta.route.upstreamModel)
        assertEquals("k3[500k]", valid.meta.route.originalModel, "meta keeps the raw picker id")
    }

    @Test
    fun `reasoning display is off so the text mirror never double-renders thinking`() = runTest {
        val p = passthroughHead(KimiProfileFixture().kimi("kimi"))
        assertEquals(ReasoningDisplay.OFF, p.showReasoning)
        assertFalse(p.replayReasoning)
    }
}
