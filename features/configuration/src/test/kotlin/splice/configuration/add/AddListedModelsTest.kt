// What `splice add` concludes about a provider's model list per dialect: read where splice can, said plainly where it
// cannot, and a list that fails on openai-responses never stops the add.
package splice.configuration.add

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.ModelEntry
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader

class AddListedModelsTest {
    private val env = EnvReader { name -> if (name == "RESP_KEY") "synthetic-key" else null }

    private fun provider(dialect: Dialect, base: String = "https://api.example.test/v1") = ProviderConfig(
        dialect = dialect,
        baseUrl = base,
        auth = AuthConfig(kind = "api-key", env = "RESP_KEY"),
    )

    @Test
    fun `an openai-responses list is read from the url splice models asks, in either envelope`() {
        val asked = mutableListOf<String>()
        val http = AddHttp { _, url, _, _ ->
            asked += url
            AddHttpReply(200, """{"models":[{"slug":"gpt-a","context_window":400000},{"slug":"gpt-b"}]}""")
        }
        val checks = AddChecks(TerminalOutput { }, http)

        val listed = checks.listedModels(provider(Dialect.OPENAI_RESPONSES), "resp", env)

        assertEquals(listOf("https://api.example.test/v1/models"), asked)
        assertEquals(listOf("gpt-a", "gpt-b"), (listed as ListedModels.Listed).ids)
        assertEquals(mapOf("gpt-a" to 400_000L), listed.windows)
    }

    @Test
    fun `an openai-responses list that cannot be read warns and lets the add go on with the entered models`() {
        val checks = AddChecks(TerminalOutput { }, AddHttp { _, _, _, _ -> AddHttpReply(500, "") })

        val listed = checks.listedModels(provider(Dialect.OPENAI_RESPONSES), "resp", env)
        val verdict = checks.modelsListed(listOf("gpt-a"), listed)

        assertTrue(verdict.ok, "an unreadable responses list must not refuse the add: $verdict")
        assertTrue(verdict.detail.startsWith("WARNING: HTTP 500"), verdict.detail)
        assertTrue(verdict.detail.contains("used as given"), verdict.detail)
    }

    @Test
    fun `an openai-chat server with no model list lets the add go on with the entered models`() {
        listOf(404, 500).forEach { status ->
            val checks = AddChecks(TerminalOutput { }, AddHttp { _, _, _, _ -> AddHttpReply(status, "") })

            val verdict = checks.modelsListed(
                listOf("m"),
                checks.listedModels(provider(Dialect.OPENAI_CHAT), "chat", env),
            )

            assertTrue(verdict.ok, "HTTP $status from /models must not refuse the add: $verdict")
        }
    }

    @Test
    fun `an openai-chat server that refuses the credential still stops the add`() {
        val checks = AddChecks(TerminalOutput { }, AddHttp { _, _, _, _ -> AddHttpReply(401, "") })

        val verdict = checks.modelsListed(
            listOf("m"),
            checks.listedModels(provider(Dialect.OPENAI_CHAT), "chat", env),
        )

        assertEquals(false, verdict.ok)
    }

    @Test
    fun `a passthrough on the person's own login is said to have no credential to read its list with`() {
        val checks = AddChecks(TerminalOutput { }, AddHttp { _, _, _, _ -> error("nothing may be asked") })
        val login = provider(Dialect.ANTHROPIC_PASSTHROUGH).copy(auth = AuthConfig(kind = AuthKind.Client.wire))

        val listed = checks.listedModels(login, "pass", env)
        val verdict = checks.modelsListed(listOf("claude-x"), listed)

        assertEquals(ListedModels.NoCredential, listed)
        assertTrue(verdict.ok)
        assertTrue(verdict.detail.contains("forwards your own login"), verdict.detail)
    }

    /** Anthropic's /v1/models as it answers: newest first, each model under its dated ID, and 20 rows unless asked
     *  for more. The oldest of these 21 is claude-haiku-4-5-20251001. */
    private val anthropicList = AddHttp { _, url, _, _ ->
        val rows = List(ANTHROPIC_DEFAULT_PAGE) { n -> "claude-newer-${n + 1}-20261101" } + "claude-haiku-4-5-20251001"
        val page = if ("limit=1000" in url) rows else rows.take(ANTHROPIC_DEFAULT_PAGE)
        AddHttpReply(200, page.joinToString(",", """{"data":[""", """],"has_more":false}""") { row(it) })
    }

    /** A listed row: the oldest carries a window, which a row declared under its undated ID is checked against. */
    private fun row(id: String) =
        if (id == "claude-haiku-4-5-20251001") """{"id":"$id","context_window":200000}""" else """{"id":"$id"}"""

    private val anthropicKey = provider(Dialect.ANTHROPIC_PASSTHROUGH, "https://api.anthropic.test")

    /** Anthropic's list as it gates it: the key read from `x-api-key`, and [version] in `anthropic-version`; anything
     *  else is refused as Anthropic refuses it. */
    private fun anthropicRequiring(version: String) = AddHttp { method, url, headers, body ->
        val sent = headers.mapKeys { (name, _) -> name.lowercase() }
        if (sent["x-api-key"] == "synthetic-key" && sent["anthropic-version"] == version) {
            anthropicList(method, url, headers, body)
        } else {
            AddHttpReply(401, """{"type":"error","error":{"type":"authentication_error"}}""")
        }
    }

    @Test
    fun `an anthropic list is asked with the key and version Anthropic wants, the provider's own version winning`() {
        val defaults = AddChecks(TerminalOutput { }, anthropicRequiring("2023-06-01"))
        val asked = defaults.modelsListed(listOf("claude-haiku-4-5"), defaults.listedModels(anthropicKey, "a", env))
        assertTrue(asked.ok, asked.detail)
        val pinned = anthropicKey.copy(extraHeaders = mapOf("anthropic-version" to "2099-01-01"))
        val own = AddChecks(TerminalOutput { }, anthropicRequiring("2099-01-01"))
        val pinnedAsked = own.modelsListed(listOf("claude-haiku-4-5"), own.listedModels(pinned, "a", env))
        assertTrue(pinnedAsked.ok, pinnedAsked.detail)
    }

    private fun anthropicVerdict(model: String): AddCheck {
        val checks = AddChecks(TerminalOutput { }, anthropicList)
        return checks.modelsListed(listOf(model), checks.listedModels(anthropicKey, "anthropic", env))
    }

    @Test
    fun `an anthropic list is asked for its largest page, so a model past the first 20 is listed`() {
        val verdict = anthropicVerdict("claude-haiku-4-5-20251001")
        assertTrue(verdict.ok, verdict.detail)
    }

    @Test
    fun `a model declared under its undated name is listed by its dated ID, and an unlisted one still stops the add`() {
        val undated = anthropicVerdict("claude-haiku-4-5")
        assertTrue(undated.ok, undated.detail)
        val unlisted = anthropicVerdict("claude-haiku-4")
        assertEquals(false, unlisted.ok, unlisted.detail)
    }

    @Test
    fun `an anthropic list counts its rows once, not again under their undated names`() {
        val checks = AddChecks(TerminalOutput { }, anthropicList)
        val verdict = checks.modelsListed(emptyList(), checks.listedModels(anthropicKey, "anthropic", env))
        assertEquals("discovered 21 model(s) from the endpoint", verdict.detail)
    }

    @Test
    fun `a model declared under its undated name is checked against the dated row's window`() {
        val checks = AddChecks(TerminalOutput { }, anthropicList)
        val listed = checks.listedModels(anthropicKey, "anthropic", env)
        val verdict = checks.modelWindows(listOf(ModelEntry("claude-haiku-4-5", contextWindow = 1_000_000)), listed)
        assertEquals(false, verdict.ok, verdict.detail)
        assertEquals("claude-haiku-4-5 declares 1000000, provider serves 200000", verdict.detail)
    }

    @Test
    fun `an explicit undated row keeps its own window ahead of a dated snapshot's undated alias`() {
        val checks = answering(
            """{"data":[{"id":"claude-haiku-4-5-20251001","context_window":100000},
                {"id":"claude-haiku-4-5","context_window":200000}]}""",
        )
        val listed = checks.listedModels(anthropicKey, "anthropic", env)
        val verdict = checks.modelWindows(listOf(ModelEntry("claude-haiku-4-5", contextWindow = 200_000)), listed)
        assertTrue(verdict.ok, verdict.detail)
    }

    /** Checks against an endpoint that answers every ask with [body]. */
    private fun answering(body: String) =
        AddChecks(TerminalOutput { }, AddHttp { _, _, _, _ -> AddHttpReply(200, body) })

    /** A list another splice machine's door answers: each row under the door's own ID, with the provider's own ID
     *  among the names it answers to (`aliases`). Discovery reads those names, so a row declared under one is that
     *  listed model, checked against its window. */
    @Test
    fun `a row declared under a name the endpoint lists it by is listed, and checked against that row's window`() {
        val checks = answering(
            """{"data":[{"id":"claude-codex--gpt-6-astra","aliases":["gpt-6-astra"],"max_input_tokens":272000}]}""",
        )
        val door = provider(Dialect.ANTHROPIC_PASSTHROUGH, "http://door.test/door")
        val listed = checks.listedModels(door, "door", env)
        val verdict = checks.modelsListed(listOf("gpt-6-astra"), listed)
        assertTrue(verdict.ok, verdict.detail)
        val window = checks.modelWindows(listOf(ModelEntry("gpt-6-astra", contextWindow = 1_000_000)), listed)
        assertEquals("gpt-6-astra declares 1000000, provider serves 272000", window.detail)
    }

    @Test
    fun `a list answered as a bare array is read, as discovery reads it`() {
        val checks = answering("""[{"id":"m1"},{"id":"m2"}]""")
        val listed = checks.listedModels(provider(Dialect.OPENAI_CHAT), "chat", env)
        assertEquals("all 1 row(s) listed by the endpoint", checks.modelsListed(listOf("m2"), listed).detail)
    }

    @Test
    fun `an answer that holds no model list warns instead of refusing every entered model as unlisted`() {
        listOf("""{"object":"error","message":"busy"}""", """{"data":[{"name":"no id"}]}""").forEach { body ->
            val checks = answering(body)
            val listed = checks.listedModels(provider(Dialect.OPENAI_CHAT), "chat", env)
            val verdict = checks.modelsListed(listOf("m1"), listed)
            assertTrue(verdict.ok, "$body: ${verdict.detail}")
            assertTrue(verdict.detail.startsWith("WARNING: "), verdict.detail)
        }
    }

    /** The Codex backend's row: 272000 by default, and up to its max_context_window for a row that asks for more. */
    @Test
    fun `a window above a row's default and within the ceiling it accepts fits, and one above that is refused`() {
        val checks = answering(
            """{"models":[{"slug":"gpt-6-astra","context_window":272000,"max_context_window":872000}]}""",
        )
        val listed = checks.listedModels(provider(Dialect.OPENAI_RESPONSES), "codex", env)
        val within = checks.modelWindows(listOf(ModelEntry("gpt-6-astra", contextWindow = 872_000)), listed)
        assertTrue(within.ok, within.detail)
        assertEquals(
            "gpt-6-astra fits: declares 872000, provider serves 272000 and accepts up to 872000",
            within.detail,
        )
        val over = checks.modelWindows(listOf(ModelEntry("gpt-6-astra", contextWindow = 1_000_000)), listed)
        assertEquals(false, over.ok, over.detail)
        assertEquals("gpt-6-astra declares 1000000, provider serves 272000 and accepts up to 872000", over.detail)
    }
}

/** How many rows Anthropic's /v1/models answers when no limit is asked for. */
private const val ANTHROPIC_DEFAULT_PAGE = 20
