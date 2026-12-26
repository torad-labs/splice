package splice.topology
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import splice.core.GATEWAY_VERSION
import splice.core.client.SPLICE_CLIENT_HEADER
import splice.core.model.ClientWindow
import splice.core.model.ModelEntry
import splice.core.model.WindowUsage
import splice.core.topology.AuthConfig
import splice.core.topology.DaemonConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.HeadModel
import splice.core.topology.ProviderConfig
import splice.core.topology.QuirksConfig
import splice.core.topology.SwitchedOff
import splice.core.topology.ToolSurfaceConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyExtensions
import splice.core.topology.TopologyKnobLayer
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Path

class TopologyConfigOverridesTest {
    @Test
    fun `code mode memory budget has its serialized key and rejects a nonpositive limit`() {
        val config = Json.decodeFromString<QuirksConfig>("""{"code_mode_memory_mb":4096}""")
        assertEquals(4096L, config.codeModeMemoryMb)
        assertNull(Json.decodeFromString<QuirksConfig>("{}").codeModeMemoryMb)
        assertThrows(IllegalArgumentException::class.java) {
            val invalid = Json.decodeFromString<QuirksConfig>("""{"code_mode_memory_mb":0}""")
            error("Accepted an invalid memory budget: ${invalid.codeModeMemoryMb}")
        }
    }

    @Test
    fun `code mode settings that leave no room for a script are refused, and the smallest that fit are taken`() {
        val refused = listOf(
            """{"code_mode_heap":12288}""",
            """{"code_mode_memory_mb":1024}""",
            """{"code_mode_heap":0}""",
            """{"code_mode_workers":0}""",
        )
        for (quirks in refused) {
            val decode = Executable { val _ = Json.decodeFromString<QuirksConfig>(quirks) }
            assertThrows(IllegalArgumentException::class.java, decode, quirks)
        }
        assertEquals(1216L, Json.decodeFromString<QuirksConfig>("""{"code_mode_memory_mb":1216}""").codeModeMemoryMb)
        val large = Json.decodeFromString<QuirksConfig>("""{"code_mode_heap":12288,"code_mode_memory_mb":24768}""")
        assertEquals(12288, large.codeModeHeapMb)
    }

    private val topology = Topology(
        daemon = DaemonConfig(controlPort = 4123),
        providers = mapOf(
            "codex" to ProviderConfig(
                dialect = Dialect.OPENAI_RESPONSES,
                baseUrl = "https://toml.example/codex",
                auth = AuthConfig("chatgpt-oauth", file = "~/custom/codex.json"),
                models = listOf(ModelEntry("toml-codex", contextWindow = 100_000)),
            ),
            "grok" to ProviderConfig(
                dialect = Dialect.OPENAI_RESPONSES,
                baseUrl = "https://toml.example/grok",
                auth = AuthConfig("grok-oauth", file = "~/custom/grok.json"),
                models = listOf(ModelEntry("toml-grok", contextWindow = 200_000)),
            ),
        ),
        heads = mapOf(
            "codex" to HeadConfig("codex", 4101, "claude-codex--", "toml-codex"),
            "grok" to HeadConfig("grok", 4102, "claude-grok--", "toml-grok"),
        ),
    )

    @Test
    fun `topology seeds every legacy management knob it owns`() {
        val layer = TopologyKnobLayer(topology).configOverrides()
        assertEquals("4123", layer["controlPort"])
        assertEquals("4101", layer["port"])
        assertEquals("toml-codex", layer["pinnedModel"])
        assertEquals("https://toml.example/codex", layer["chatgptApiBase"])
        // The sign-in files are not seeded: codexAuthPath and grokAuthPath retired on Nov 9, 2026, and a head signs in
        // with its provider's auth.file, so a seeded key would only be a knob nothing reads.
        assertFalse("codexAuthPath" in layer)
        assertEquals("4102", layer["grokPort"])
        assertEquals("toml-grok", layer["grokModel"])
        assertEquals("https://toml.example/grok", layer["xaiApiBase"])
        assertFalse("grokAuthPath" in layer)
    }

    /** Two ChatGPT heads never took the old single-head settings. With one of them off, the other is not the only one:
     *  its port, model and base address stay its own. */
    @Test
    fun `a head beside one that is off keeps its own settings, and a head alone still takes the old ones`() {
        val alone = topology.copy(heads = topology.heads - "grok", providers = topology.providers - "grok")
        assertEquals(setOf("codex"), TopologyKnobLayer(alone).soleLegacyHeadKeys())
        assertEquals("4101", TopologyKnobLayer(alone).configOverrides()["port"])

        val second = SwitchedOff("heads.second", "port expects integer", names = setOf("second"), runsOn = "codex")
        val beside = TopologyKnobLayer(alone.copy(extensions = TopologyExtensions(off = listOf(second))))
        assertEquals(emptySet<String>(), beside.soleLegacyHeadKeys())
        listOf("port", "pinnedModel", "chatgptApiBase").forEach { assertNull(beside.configOverrides()[it], it) }
    }

    @Test
    fun `head key text cannot seed Grok management knobs`() {
        val unrelated = Topology(
            providers = mapOf(
                "openrouter" to ProviderConfig(
                    dialect = Dialect.OPENAI_RESPONSES,
                    baseUrl = "https://openrouter.example",
                    auth = AuthConfig("api-key"),
                ),
            ),
            heads = mapOf(
                "not-grok" to HeadConfig("openrouter", 4107, "claude-router--", "router-model"),
            ),
        )
        val layer = TopologyKnobLayer(unrelated).configOverrides()

        assertNull(layer["grokPort"])
        assertNull(layer["grokModel"])
        assertNull(layer["xaiApiBase"])
    }

    @Test
    fun `environment wins over topology for restart-applied settings`(@TempDir tempDir: Path) {
        val paths = StatePaths(baseOverride = tempDir)
        val service = ConfigService(
            paths,
            headOverrides = TopologyKnobLayer(topology).configOverrides(),
            envReader = { name ->
                when (name) {
                    "SPLICE_CONTROL_PORT" -> "5123"
                    "CLAUDEX_PINNED_MODEL" -> "env-codex"
                    else -> null
                }
            },
        )
        assertEquals(5123, service.getConfig().controlPort)
        assertEquals("env-codex", service.getConfig().pinnedModel)
    }

    @Test
    fun `context override changes exact models and fallback consistently`() {
        val provider = topology.providers.getValue("codex")
        val head = topology.heads.getValue("codex")
        val catalog = provider.catalogFor(head, contextWindowOverride = 333_000)
        assertEquals(333_000, catalog.contextWindowFor("toml-codex"))
        assertEquals(333_000, catalog.contextWindowFor("future-model"))
    }

    @Test
    fun `head owns its ordered model roster and one honest process window`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(
                ModelEntry("narrow", contextWindow = 200_000),
                ModelEntry("wide-a", contextWindow = 500_000),
                ModelEntry("wide-b", contextWindow = 500_000),
            ),
        )
        val head = topology.heads.getValue("codex").copy(
            pinnedModel = "wide-b",
            models = listOf(HeadModel("wide-b", "opus"), HeadModel("wide-a", "sonnet")),
            contextWindow = 500_000,
        )

        val catalog = provider.catalogFor(head)

        assertEquals(listOf("wide-b", "wide-a"), catalog.availableModelIds())
        assertEquals(provider.models.map { it.id }, provider.catalogFor(head.copy(models = null)).availableModelIds())
        assertEquals(setOf(500_000L), catalog.models.map { it.contextWindow }.toSet())
        assertThrows(IllegalArgumentException::class.java) {
            provider.catalogFor(head.copy(models = listOf(HeadModel("not-declared-by-provider"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.catalogFor(head.copy(models = emptyList()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.catalogFor(
                head.copy(models = listOf(HeadModel("wide-b", "opus"), HeadModel("wide-a", "OPUS"))),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.catalogFor(head.copy(models = listOf(HeadModel("wide-b", "turbo"))))
        }
        // DR-44d: duplicate model IDS reject (the arm above pins duplicate SLOTS; this claim was
        // enforced but unpinned — a stale roster line repeating an id must fail loud, not last-wins).
        assertThrows(IllegalArgumentException::class.java) {
            provider.catalogFor(
                head.copy(models = listOf(HeadModel("wide-b", "opus"), HeadModel("wide-b", "sonnet"))),
            )
        }
    }

    // DR-44a: the pinned-membership failure names the id, the roster, and the knob provenance —
    // resolveHeadConfig swaps pinned_model with the pinnedModel/grokModel knob for oauth heads, so
    // the failing id can come from env/config.json/PATCH and appear NOWHERE in splice.toml. An
    // operator grepping the TOML for a bare "pinned model must belong" message found nothing.
    @Test
    fun `pinned-membership failure names the id, the roster, and the knob provenance`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(
                ModelEntry("narrow", contextWindow = 200_000),
                ModelEntry("wide-a", contextWindow = 500_000),
            ),
        )
        val head = topology.heads.getValue("codex").copy(
            pinnedModel = "env-seeded-ghost",
            models = listOf(HeadModel("wide-a", "opus"), HeadModel("narrow", "sonnet")),
        )

        val failure = assertThrows(IllegalArgumentException::class.java) { provider.catalogFor(head) }

        val message = failure.message.orEmpty()
        assertTrue(message.contains("'env-seeded-ghost'"), message)
        assertTrue(message.contains("wide-a, narrow"), message)
        assertTrue(message.contains("pinnedModel/grokModel knob"), message)
    }

    // [providers.*.quirks.tool_surface] — the nullable-overlay idiom (Topology.kt): an absent
    // table parses to null, and a present table carries every field through untouched. The
    // TOML->ToolDeferralPolicy mapping itself (toolDeferralPolicy, incl. the enabled=false and
    // daemon-wide-off cases) lives in :app's Daemon.kt and cannot be reached from :core — this
    // pins the shape :app's mapper reads.
    @Test
    fun `tool_surface quirks table - absent parses null, present carries every field`() {
        val absent = topology.providers.getValue("codex").quirks.toolSurface
        assertNull(absent)

        val withTable = topology.providers.getValue("codex").copy(
            quirks = QuirksConfig(
                toolSurface = ToolSurfaceConfig(
                    enabled = true,
                    deferPrefixes = listOf("mcp__"),
                    defer = listOf("Task"),
                    eager = listOf("mcp__exa__web_search_exa"),
                    minDeferred = 6,
                    searchLimit = 5,
                    searchRounds = 2,
                ),
            ),
        )
        val table = withTable.quirks.toolSurface!!
        assertEquals(true, table.enabled)
        assertEquals(listOf("mcp__"), table.deferPrefixes)
        assertEquals(listOf("Task"), table.defer)
        assertEquals(listOf("mcp__exa__web_search_exa"), table.eager)
        assertEquals(6, table.minDeferred)
        assertEquals(5, table.searchLimit)
        assertEquals(2, table.searchRounds)
    }

    // ktoml hands back a QUOTED TOML key with its quote characters intact, and
    // `extra_headers = { "anthropic-version" = "..." }` is both valid TOML and the natural thing
    // to write for a dashed header name. Unnormalized, that ships a header literally named
    // "anthropic-version" — quotes included — to the upstream. Both spellings must agree.
    @Test
    fun `staticHeaders strips TOML key quoting so both spellings agree`() {
        val quoted = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://api.anthropic.com",
            auth = AuthConfig("client"),
            extraHeaders = mapOf("\"anthropic-version\"" to "2023-06-01"),
        )
        val bare = quoted.copy(extraHeaders = mapOf("anthropic-version" to "2023-06-01"))
        assertEquals(mapOf("anthropic-version" to "2023-06-01"), quoted.staticHeaders)
        assertEquals(quoted.staticHeaders, bare.staticHeaders)
    }

    // Nov 14, 2026: a company gateway in front of a provider reads which splice, and which version, a request came
    // through, from RFC 9110's Via line. Off unless the table asks; a Via the table writes itself is the one that
    // rides. custom-provider (cp-identity, Nov 20): send_version also sends splice's own version as a header, so a
    // splice server can turn away an outdated client in its own words; a Via the table writes itself still replaces
    // splice's Via, but that header is untouched since nothing in extra_headers names it.
    @Test
    fun `send_version adds splice's Via line and version header, and a Via in extra_headers replaces only the Via`() {
        val plain = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://gateway.example.test",
            auth = AuthConfig("api-key"),
            extraHeaders = mapOf("x-team" to "platform"),
        )
        assertEquals(mapOf("x-team" to "platform"), plain.staticHeaders)
        val announced = plain.copy(sendVersion = true)
        assertEquals(
            mapOf(
                "Via" to "1.1 splice (splice/$GATEWAY_VERSION)",
                SPLICE_CLIENT_HEADER to GATEWAY_VERSION,
                "x-team" to "platform",
            ),
            announced.staticHeaders,
        )
        val own = announced.copy(extraHeaders = mapOf("Via" to "1.1 acme-edge"))
        assertEquals(mapOf("Via" to "1.1 acme-edge", SPLICE_CLIENT_HEADER to GATEWAY_VERSION), own.staticHeaders)
    }

    @Test
    fun `forward_headers naming a login or a connection header refuses boot, and a tag passes`(@TempDir tmp: Path) {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://gateway.example.test",
            auth = AuthConfig("api-key"),
            forwardHeaders = listOf("X-Acme-Team", "Authorization"),
        )
        val head = HeadConfig("acme", 3107, "acme--")
        val refused = Topology(providers = mapOf("acme" to provider), heads = mapOf("acme" to head))
        val findings = TopologyFindings.of(refused, stateBase = tmp, rosters = false)
        assertEquals(listOf("providers.acme.forward_headers"), findings.map { it.path }.filter { "forward" in it })
        val tagOnly = refused.copy(providers = mapOf("acme" to provider.copy(forwardHeaders = listOf("X-Acme-Team"))))
        assertTrue(TopologyFindings.of(tagOnly, stateBase = tmp, rosters = false).none { "forward" in it.path })
        assertEquals(listOf("x-acme-team"), provider.forwarded.carried)
    }

    @Test
    fun `the launch owner cannot be forwarded but other x-splice headers can be named`(@TempDir tmp: Path) {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://gateway.example.test",
            auth = AuthConfig("api-key"),
            forwardHeaders = listOf(" x-SPLICE-launch-owner ", "x-splice-no-hold"),
        )
        val topology = Topology(providers = mapOf("acme" to provider))
        val finding = TopologyFindings.of(topology, stateBase = tmp, rosters = false)
            .single { it.path == "providers.acme.forward_headers" }
        assertTrue("x-SPLICE-launch-owner" in finding.message)
        assertTrue("x-splice-no-hold" !in finding.message)
    }

    @Test
    fun `a forwarded client login boots without rows and ignores legacy picker restrictions`() {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://api.example.test",
            auth = AuthConfig("client"),
        )
        val head = HeadConfig("client", 3107, "claude-client--")
        val empty = provider.catalogFor(head)
        assertTrue(empty.client.open)
        assertTrue(empty.models.isEmpty())
        assertTrue(empty.contains("synthetic-new-model"))
        val metadata = provider.copy(models = listOf(ModelEntry("synthetic-priced-model", contextWindow = 200_000)))
        val legacy = metadata.catalogFor(
            head.copy(pinnedModel = "synthetic-retired-model", models = listOf(HeadModel("synthetic-retired-model"))),
        )
        assertTrue(legacy.client.open)
        assertEquals(
            "synthetic-retired-model",
            legacy.pinnedModel,
            "the launch default survives without admission limits",
        )
        assertEquals(listOf("synthetic-priced-model"), legacy.availableModelIds())
        assertTrue(legacy.contains("synthetic-new-model"))
    }

    @Test
    fun `client auth rejects configured upstream credentials case-insensitively`() {
        listOf("\"aUtHoRiZaTiOn\"", "\"X-Api-Key\"").forEach { header ->
            assertThrows(IllegalArgumentException::class.java) {
                ProviderConfig(
                    dialect = Dialect.ANTHROPIC_PASSTHROUGH,
                    baseUrl = "https://api.anthropic.com",
                    auth = AuthConfig("client"),
                    extraHeaders = mapOf(header to "splice-held-secret"),
                )
            }
        }
    }

    @Test
    fun `non-client auth may configure its own upstream credential headers`() {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://api.anthropic.com",
            auth = AuthConfig("api-key"),
            extraHeaders = mapOf("\"Authorization\"" to "Bearer configured", "X-API-KEY" to "configured"),
        )

        assertEquals(
            mapOf("Authorization" to "Bearer configured", "X-API-KEY" to "configured"),
            provider.staticHeaders,
        )
    }

    // ABSENT means "keep the head's base profile", never "false" — the nullable-overlay idiom.
    // Non-nullable knobs would make a pre-campaign splice.toml silently neuter a kimi head.
    @Test
    fun `passthrough quirks are absent by default so a base profile survives`() {
        val q = QuirksConfig()
        assertNull(q.mfjs)
        assertNull(q.stripCacheControl)
        assertNull(q.synthesizeSignatures)
        assertNull(q.mapThinkingAdaptive)
        assertNull(q.stripSamplingParams)
        assertNull(q.blockAllowlist)
    }

    // DR-80 (assembly sweep): the legacy single-head knobs were seeded from heads.firstOrNull of
    // the kind into the SHARED knob layer — with TWO chatgpt-oauth heads, the second inherited the
    // first's port (declared-only portCollisions never fires; the collision is created at resolve
    // time), pinned model, base and the first ACCOUNT's auth file. Two-plus heads = the per-head
    // TOML is the only coherent source; the legacy knobs must stay unseeded.
    @Test
    fun `legacy knobs are not seeded when a kind has two heads - DR-80`() {
        val twoCodex = Topology(
            daemon = DaemonConfig(controlPort = 4123),
            providers = mapOf(
                "codex-a" to ProviderConfig(
                    dialect = Dialect.OPENAI_RESPONSES,
                    baseUrl = "https://a.example",
                    auth = AuthConfig("chatgpt-oauth", file = "~/a/auth.json"),
                    models = listOf(ModelEntry("m-a", contextWindow = 100_000)),
                ),
                "codex-b" to ProviderConfig(
                    dialect = Dialect.OPENAI_RESPONSES,
                    baseUrl = "https://b.example",
                    auth = AuthConfig("chatgpt-oauth", file = "~/b/auth.json"),
                    models = listOf(ModelEntry("m-b", contextWindow = 100_000)),
                ),
            ),
            heads = mapOf(
                "one" to HeadConfig("codex-a", 4201, "claude-one--", "m-a"),
                "two" to HeadConfig("codex-b", 4202, "claude-two--", "m-b"),
            ),
        )
        val out = TopologyKnobLayer(twoCodex).configOverrides()
        listOf("port", "pinnedModel", "chatgptApiBase", "codexAuthPath").forEach { knob ->
            assertFalse(out.containsKey(knob), "$knob must not be seeded first-head-wins: $out")
        }
        assertTrue(
            TopologyKnobLayer(twoCodex).soleLegacyHeadKeys().isEmpty(),
            "neither of two same-kind heads is the sole legacy head",
        )
    }

    // The single-head fixture keeps seeding (the `topology seeds every legacy management knob it
    // owns` pin above) — this adds the solo-keys fact the resolve side gates on.
    @Test
    fun `codex rows compact at audited headroom for every client selector window`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(
                ModelEntry("gpt-5.6-luna", contextWindow = 272_000),
                ModelEntry("gpt-6-sol", contextWindow = 872_000),
            ),
        )
        val catalog = provider.catalogFor(topology.heads.getValue("codex").copy(pinnedModel = "gpt-6-sol"))
        val thresholds = listOf(
            200_000L to 153_000L,
            272_000L to 214_200L,
            400_000L to 323_000L,
            872_000L to 724_200L,
            1_000_000L to 833_000L,
        )
        val usage = WindowUsage(catalog)
        for ((clientWindow, threshold) in thresholds) {
            val selected = ClientWindow.Stated(clientWindow)
            assertEquals(
                threshold.toDouble() / (272_000 - 39_621),
                usage.of("gpt-5.6-luna", selected).factor,
                1e-12,
                "luna5.6: clean-pair p99 growth 7830 + own p99 generation 31791",
            )
            assertEquals(
                threshold.toDouble() / (872_000 - 12_892),
                usage.of("gpt-6-sol", selected).factor,
                1e-12,
                "sol6: clean-pair p99 growth 1290 + own p99 generation 11602",
            )
        }
    }

    @Test
    fun `sol6 compaction trigger stays above eighty percent of its real window`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(ModelEntry("gpt-6-sol", contextWindow = 872_000)),
        )
        val catalog = provider.catalogFor(topology.heads.getValue("codex").copy(pinnedModel = "gpt-6-sol"))
        val budget = splice.core.model.CompactionBudgets.forRow(catalog, "gpt-6-sol")!!
        assertEquals(12_892, budget.totalTokens)
        assertTrue(872_000 - budget.totalTokens >= 872_000 * 80 / 100)
    }

    @Test
    fun `preflight owns rare jumps so ordinary reserve uses clean p95 growth`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(
                ModelEntry("gpt-5.6-sol", contextWindow = 272_000),
                ModelEntry("gpt-6-astra", contextWindow = 872_000),
            ),
        )
        val catalog = provider.catalogFor(topology.heads.getValue("codex").copy(pinnedModel = "gpt-6-astra"))
        assertEquals(27_611, splice.core.model.CompactionBudgets.forRow(catalog, "gpt-5.6-sol")?.totalTokens)
        assertEquals(30_521, splice.core.model.CompactionBudgets.forRow(catalog, "gpt-6-astra")?.totalTokens)
    }

    @Test
    fun `the retired oracle row retains its raw usage without an audited reserve`() {
        val provider = topology.providers.getValue("codex").copy(
            models = listOf(ModelEntry("gpt-5-codex", contextWindow = 272_000)),
        )
        val catalog = provider.catalogFor(topology.heads.getValue("codex").copy(pinnedModel = "gpt-5-codex"))
        assertEquals(null, splice.core.model.CompactionBudgets.forRow(catalog, "gpt-5-codex"))
        assertEquals(272_000L, WindowUsage(catalog).of("gpt-5-codex", ClientWindow.Hint()).scale(272_000))
    }

    @Test
    fun `a single legacy head per kind is the sole legacy head - DR-80 control`() {
        assertEquals(setOf("codex", "grok"), TopologyKnobLayer(topology).soleLegacyHeadKeys())
    }
}

// compact_effort is RETIRED (2026-09-05, operator law): a compaction is built exactly like a turn
// and inherits the session's model and effort, or the prompt cache misses the whole transcript on
// the most expensive turn class there is. The key still parses so a config that sets it fails
// loudly at load, naming the fix, instead of being ignored in silence.
class QuirksConfigRetiredKnobTest {

    @Test
    fun `a decoded compatibility key stays flat when serialized again`() {
        val text = """{"effort_ceiling":"max","replay_reasoning":false}"""
        val quirks = Json.decodeFromString<QuirksConfig>(text)
        val encoded = Json.encodeToString(QuirksConfig.serializer(), quirks)
        assertEquals(Json.parseToJsonElement(text), Json.parseToJsonElement(encoded))
    }

    @Test
    fun `compact_effort fails loudly at config load, naming the fix`() {
        val ex = assertThrows(IllegalArgumentException::class.java) { QuirksConfig(compactEffort = "low") }
        assertTrue("compact_effort" in ex.message!! && "retired" in ex.message!!, ex.message)
        assertNull(QuirksConfig().compactEffort, "absent stays absent")
    }
}
