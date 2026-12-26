// NEW: 2026-09-22 — the transport half of `splice models`: which credential is presented, which
// headers ride, and how each status becomes an answer the operator can act on. No socket: the HTTP
// seam is a lambda that records what it was asked for.
package splice.models.list

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader

/** The fixture endpoint, named once: several cases build URLs on it, and spelling it out put each
 *  of them past the line limit. */
private const val TEST_BASE = "https://api.example.test"

/** A loopback base_url, which [ProviderConfig.isLocal] reads as a local runtime by default. */
private const val LOCAL_BASE = "http://127.0.0.1:8099/v1"

/** An endpoint that served a roster with nothing in it — an answer, not a failure. */
private const val EMPTY_LIST = """{"data":[]}"""

class ModelsProbeTest {

    private val env = EnvReader { name -> if (name == "TEST_API_KEY") "key-abc" else null }
    private val asked = mutableListOf<Pair<String, Map<String, String>>>()
    private val credentialReads = mutableListOf<String>()
    private val credentials = ModelCredentialSource { provider, key, readEnv ->
        credentialReads += key
        assertEquals("test", key)
        readEnv(provider.auth.effectiveApiKeyEnv(key))
    }

    private fun provider(
        dialect: Dialect = Dialect.OPENAI_CHAT,
        baseUrl: String = "$TEST_BASE/v1",
        kind: String = "api-key",
    ) = ProviderConfig(
        dialect = dialect,
        baseUrl = baseUrl,
        auth = AuthConfig(kind = kind, env = "TEST_API_KEY"),
    )

    private fun probeWith(answer: ModelsAnswer) = ModelsProbe(
        http = { url, headers -> answer.also { asked += url to headers } },
        credentials = credentials,
    )

    private fun roster(provider: ProviderConfig, answer: ModelsAnswer): UpstreamRoster =
        probeWith(answer).probe("test", provider, env).roster

    private fun ok(body: String) = ModelsAnswer.Answered(200, body)

    @Test
    fun `an openai-chat provider is asked at its dialect path with a bearer`() {
        val answer = roster(provider(), ok("""{"data":[{"id":"m-1","context_length":128000}]}"""))
        assertEquals("$TEST_BASE/v1/models", asked.single().first)
        assertEquals("Bearer key-abc", asked.single().second["Authorization"])
        assertTrue(answer is UpstreamRoster.Published)
        assertEquals("m-1", (answer as UpstreamRoster.Published).models.single().id)
    }

    @Test
    fun `an anthropic provider also gets x-api-key and a version, and its own header wins`() {
        roster(provider(dialect = Dialect.ANTHROPIC_PASSTHROUGH, baseUrl = TEST_BASE), ok(EMPTY_LIST))
        val headers = asked.single().second
        assertEquals("$TEST_BASE/v1/models?limit=1000", asked.single().first)
        assertEquals("key-abc", headers["x-api-key"])
        assertEquals("2023-06-01", headers["anthropic-version"])
        asked.clear()
        // A provider that declares its own version header is not silently overridden by the default:
        // the operator's splice.toml is the same source a TURN reads.
        roster(
            provider(dialect = Dialect.ANTHROPIC_PASSTHROUGH, baseUrl = TEST_BASE)
                .copy(extraHeaders = mapOf("anthropic-version" to "2026-01-01")),
            ok(EMPTY_LIST),
        )
        assertEquals("2026-01-01", asked.single().second["anthropic-version"])
    }

    @Test
    fun `configured auth still overrides resolved auth for standalone discovery`() {
        roster(provider().copy(extraHeaders = mapOf("authorization" to "Bearer configured-key")), ok(EMPTY_LIST))
        assertEquals("Bearer configured-key", asked.single().second["Authorization"])
    }

    @Test
    fun `models_url outranks the dialect path`() {
        roster(
            provider(dialect = Dialect.ANTHROPIC_PASSTHROUGH, baseUrl = "$TEST_BASE/anthropic")
                .copy(modelsUrl = "$TEST_BASE/models"),
            ok(EMPTY_LIST),
        )
        assertEquals("$TEST_BASE/models?limit=1000", asked.single().first)
    }

    @Test
    fun `an anthropic list is asked for its largest page, and a dated id answers to its undated name`() {
        val answer = roster(
            provider(dialect = Dialect.ANTHROPIC_PASSTHROUGH, baseUrl = TEST_BASE),
            ok("""{"data":[{"id":"claude-haiku-4-5-20251001"}],"has_more":false}"""),
        )
        assertEquals("$TEST_BASE/v1/models?limit=1000", asked.single().first)
        val model = (answer as UpstreamRoster.Published).models.single()
        assertTrue("claude-haiku-4-5" in model.aliases, model.aliases.toString())
        asked.clear()
        roster(
            provider(dialect = Dialect.ANTHROPIC_PASSTHROUGH, baseUrl = TEST_BASE)
                .copy(modelsUrl = "$TEST_BASE/v1/models?limit=50"),
            ok(EMPTY_LIST),
        )
        assertEquals("$TEST_BASE/v1/models?limit=50", asked.single().first, "a limit the operator set stands")
    }

    @Test
    fun `a refused credential names the sign-in, and any other status names itself`() {
        val refused = roster(provider(), ModelsAnswer.Answered(401, ""))
        assertTrue(refused is UpstreamRoster.Unreadable)
        assertTrue((refused as UpstreamRoster.Unreadable).detail.contains("TEST_API_KEY"))
        val other = roster(provider(), ModelsAnswer.Answered(404, ""))
        assertTrue((other as UpstreamRoster.Unreadable).detail.contains("404"))
    }

    // The daemon asks a missed list again a beat later only when asking again can bring it (ModelRosters): an endpoint
    // that did not answer, or answered that it cannot now. A refused credential is refused again until it changes, and
    // any other answer is the one the endpoint gives every time it is asked.
    @Test
    fun `each miss says whether asking again can bring the list`() {
        val remote = provider()
        val down = mapOf(
            "HTTP 500" to ModelsAnswer.Answered(500, ""),
            "HTTP 503" to ModelsAnswer.Answered(503, ""),
            "HTTP 429" to ModelsAnswer.Answered(429, ""),
            "nothing listening" to ModelsAnswer.NotListening("connection refused"),
            "no answer in time" to ModelsAnswer.Failed("no answer within 10 s", sent = true),
        )
        down.forEach { (what, answer) -> assertEquals(RosterMiss.ENDPOINT, missOf(roster(remote, answer)), what) }
        val local = roster(provider(baseUrl = LOCAL_BASE), ModelsAnswer.NotListening("connection refused"))
        assertEquals(RosterMiss.ENDPOINT, missOf(local), "a local runtime that is not running yet")
        assertEquals(RosterMiss.CREDENTIAL, missOf(roster(remote, ModelsAnswer.Answered(401, ""))))
        assertEquals(RosterMiss.CREDENTIAL, missOf(roster(remote, ModelsAnswer.Answered(403, ""))))
        val forwarding = roster(provider(kind = "client"), ok(EMPTY_LIST))
        assertEquals(RosterMiss.CREDENTIAL, missOf(forwarding), "no Claude account is added to ask with")
        assertEquals(RosterMiss.NOT_A_LIST, missOf(roster(remote, ModelsAnswer.Answered(404, ""))))
        assertEquals(RosterMiss.NOT_A_LIST, missOf(roster(remote, ok("<html>sign in</html>"))))
        val unparsed = ModelsAnswer.Failed("the URL does not parse", sent = false)
        assertEquals(RosterMiss.NOT_ASKED, missOf(roster(remote, unparsed)))
    }

    private fun missOf(roster: UpstreamRoster): RosterMiss? = when (roster) {
        is UpstreamRoster.Published -> null
        is UpstreamRoster.Unpublished -> roster.miss
        is UpstreamRoster.Unreadable -> roster.miss
    }

    // 2026-09-22: a responses provider publishes too — the Codex backend with a client version, an
    // api-key one at `{base}/models` (UpstreamRosterTest pins both URLs).
    @Test
    fun `a responses provider is asked for its list like any other`() {
        val responses = roster(provider(dialect = Dialect.OPENAI_RESPONSES), ok(EMPTY_LIST))
        assertTrue(responses is UpstreamRoster.Published)
        assertEquals("$TEST_BASE/v1/models", asked.single().first)
    }

    @Test
    fun `a client-auth provider is unpublished, not a failure`() {
        val client = roster(provider(kind = "client"), ok(EMPTY_LIST))
        assertTrue(client is UpstreamRoster.Unpublished)
        assertTrue((client as UpstreamRoster.Unpublished).reason.contains("your own Claude login"))
        assertTrue(asked.isEmpty())
        assertTrue(credentialReads.isEmpty(), "unpublished providers must not read credentials")
    }

    @Test
    fun `a local runtime that is not running is unpublished, while a remote silence is unreadable`() {
        val notListening = ModelsAnswer.NotListening("connection refused")
        val down = roster(provider(baseUrl = LOCAL_BASE), notListening)
        assertTrue(down is UpstreamRoster.Unpublished, "a loopback base_url is local by default")
        assertTrue((down as UpstreamRoster.Unpublished).reason.contains("not running"))
        asked.clear()
        val remote = roster(provider(), notListening)
        assertTrue(remote is UpstreamRoster.Unreadable)
    }

    @Test
    fun `a transport fault keeps its reason even on a local provider, and is never called not running`() {
        // The defect this pins: every throwable used to arrive as null, so a malformed models_url on
        // a loopback provider printed "this local runtime is not running" and sent the operator to
        // restart a process that was already up.
        val failed = ModelsAnswer.Failed("no protocol: api.example.test/models", sent = false)
        val local = roster(provider(baseUrl = LOCAL_BASE), failed)
        assertTrue(local is UpstreamRoster.Unreadable, "a transport fault is a fault, local or not")
        val detail = (local as UpstreamRoster.Unreadable).detail
        assertTrue(detail.contains("no protocol"), "the rendered reason survives: $detail")
        assertFalse(detail.contains("not running"), "absence must not be printed over a fault: $detail")
    }

    @Test
    fun `a refusal says whether splice even held a credential`() {
        // 401 with a key set and 401 with none are different problems; the status alone cannot say.
        val held = roster(provider(), ModelsAnswer.Answered(401, ""))
        assertTrue((held as UpstreamRoster.Unreadable).detail.contains("refused the stored credential"))
        val none = ModelsProbe(http = { _, _ -> ModelsAnswer.Answered(401, "") }, credentials = credentials)
            .probe("test", provider(kind = "api-key"), EnvReader { null })
            .roster
        assertTrue((none as UpstreamRoster.Unreadable).detail.contains("splice holds none"), none.detail)
    }

    // 2026-09-23 (review): a Codex access token lives ten days (JWT exp - iat, measured that day) and the
    // head refreshes it on its first turn. A start after it lapsed was told to log in again.
    @Test
    fun `a refused token past its expiry is the head's refresh to run, not a login to redo`() {
        val now = 1_790_000_000_000L
        fun refusal(expiresAtMs: Long): String {
            val oauth = object : ModelCredentialSource {
                override fun bearer(provider: ProviderConfig, key: String, env: EnvReader) = "stale-token"
                override fun expiresAtMs(provider: ProviderConfig) = expiresAtMs
            }
            val probe = ModelsProbe(
                http = { _, _ -> ModelsAnswer.Answered(401, "") },
                credentials = oauth,
                clock = { now },
            )
            val roster = probe.probe("test", provider(kind = "chatgpt-oauth"), env).roster
            return (roster as UpstreamRoster.Unreadable).detail
        }
        val expired = refusal(expiresAtMs = now - 1)
        assertTrue(expired.contains("expired at 2026-09-21T"), expired)
        assertFalse(expired.contains("splice login"), expired)
        val live = refusal(expiresAtMs = now + 60_000)
        assertTrue(live.contains("run `splice login test`"), live)
    }

    /** The Claude accounts added to a forwarding head, in the order they are asked, each presenting its token; what
     *  the endpoint makes of each is the test's answer to it. */
    private fun added(vararg tokens: String) = object : ModelCredentialSource {
        override fun bearer(provider: ProviderConfig, key: String, env: EnvReader): String? = null

        override fun heldLogins(key: String): List<HeldLogin> = tokens.map { token ->
            object : HeldLogin {
                override val headers = mapOf("Authorization" to "Bearer $token")

                override fun refused() = Unit
            }
        }
    }

    private val forwarding = provider(Dialect.ANTHROPIC_PASSTHROUGH, TEST_BASE, kind = "client")

    /** Where the list [provider] publishes is kept when [credentials] sign the ask. The key an offline start looks
     *  under is the same one, or the list would never be found again. */
    private fun keptUnder(provider: ProviderConfig, credentials: ModelCredentialSource): String {
        val probe = ModelsProbe(http = { _, _ -> ok(EMPTY_LIST) }, credentials = credentials)
        val kept = checkNotNull(probe.probe("test", provider, env).cacheKey)
        assertEquals(kept, probe.cacheKey("test", provider, env), "an offline start reads the list this ask kept")
        return kept
    }

    // Kimi's token renews several times an hour, and each renewal used to leave another list on disk for good.
    @Test
    fun `a renewed token keeps the same list, while another login or another API key keeps its own`() {
        fun signedWith(token: String) = ModelCredentialSource { _, _, _ -> token }
        val oauth = provider(kind = "kimi-oauth")
        val first = keptUnder(oauth, signedWith("token-1"))
        assertEquals(first, keptUnder(oauth, signedWith("token-2")), "a renewal is the same login")
        val otherLogin = oauth.copy(auth = oauth.auth.copy(file = "/synthetic/other-login.json"))
        assertNotEquals(first, keptUnder(otherLogin, signedWith("token-1")))
        assertEquals(keptUnder(forwarding, added("token-1")), keptUnder(forwarding, added("token-2")))
        assertNotEquals(keptUnder(provider(), signedWith("key-1")), keptUnder(provider(), signedWith("key-2")))
        assertFalse("token-1" in first, first)
    }

    @Test
    fun `an added Claude account the endpoint refuses passes the ask to the next, whose list the head gets`() {
        val probe = ModelsProbe(
            http = { _, headers ->
                when (headers["Authorization"]) {
                    "Bearer live-token" -> ok("""{"data":[{"id":"claude-listed-20251001"}]}""")
                    else -> ModelsAnswer.Answered(401, "")
                }
            },
            credentials = added("revoked-token", "live-token"),
        )
        val roster = probe.probe("claude", forwarding, env).roster as UpstreamRoster.Published
        assertEquals(listOf("claude-listed-20251001"), roster.models.map { it.id })
        assertTrue("claude-listed" in roster.models.single().aliases, "read as any Anthropic list: undated too")
    }

    @Test
    fun `an answer that is no refusal is the endpoint's own, not passed to the next account`() {
        val probe = ModelsProbe(
            http = { _, headers ->
                when (headers["Authorization"]) {
                    "Bearer live-token" -> ok("""{"data":[{"id":"claude-listed"}]}""")
                    else -> ModelsAnswer.Answered(500, "")
                }
            },
            credentials = added("first-token", "live-token"),
        )
        val detail = (probe.probe("claude", forwarding, env).roster as UpstreamRoster.Unreadable).detail
        assertTrue(detail.startsWith("HTTP 500 from"), detail)
    }

    @Test
    fun `every added Claude account refused says how many were asked, and how one is renewed or signed in again`() {
        fun refusal(vararg tokens: String): String {
            val probe = ModelsProbe(http = { _, _ -> ModelsAnswer.Answered(401, "") }, credentials = added(*tokens))
            return (probe.probe("claude", forwarding, env).roster as UpstreamRoster.Unreadable).detail
        }
        val one = refusal("dead-token")
        assertTrue(one.contains("refused the Claude account added to splice for 'claude' that it was asked"), one)
        val two = refusal("revoked-token", "other-revoked-token")
        assertTrue(two.contains("refused the 2 Claude accounts added to splice for 'claude'"), two)
        assertTrue(two.contains("(HTTP 401)"), two)
        assertFalse(two.contains("splice login"), two)
        assertTrue(two.contains("splice's accounts page"), two)
    }
}
