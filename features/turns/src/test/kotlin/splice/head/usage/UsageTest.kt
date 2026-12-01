// PORT-OF: usage pins from server/test/{control-server,codex-proxy}.test.mjs @ pre-public-port-baseline —
// warn table (ratelimit priority, critical bounds, tokens5h fallback, none), payload aliases
// + non-standard context fields, output clamp with exact log line, 5h window pruning,
// ratelimit header parsing.
package splice.head.usage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.ClientAuthProvider
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.head.ProviderAnswer
import splice.core.model.CatalogWindows
import splice.core.model.ClientModelPolicy
import splice.core.model.ClientWindow
import splice.core.model.CompactionReserve
import splice.core.model.CompactionReserveDefaults
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.WindowUsage
import splice.core.turn.AbsorbedRounds
import splice.core.turn.CacheWrite
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.usage.RateLimitState
import splice.core.usage.UsageWarnPolicy
import splice.core.util.LogSink
import splice.head.round.RoundUsage
import splice.head.wire.TurnWiring
import splice.upstream.credentials.AccountCredentialIdentitySource
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialFileEvidenceReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors

private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

private val hud = UsageHud()
private val usageJson = UsageJson()

class UsageTest {

    @Test
    fun `provider answers survive restart without quota headers and ignore older arrivals`(@TempDir tmp: Path) {
        val usage = tmp.resolve("synthetic-usage.json")
        val rates = tmp.resolve("synthetic-ratelimit.json")
        val store = UsageStore(usage, rates)
        assertNull(store.providerAnswer())
        store.observeProviderAnswer(200, 100L)
        store.observeProviderAnswer(403, 300L)
        store.observeProviderAnswer(200, 200L)
        assertEquals(ProviderAnswer(403, 300L), store.providerAnswer())
        store.flushNow()
        val restored = UsageStore(usage, rates)
        assertEquals(ProviderAnswer(403, 300L), restored.providerAnswer())
        restored.observeProviderAnswer(429, 400L)
        restored.observeProviderAnswer(200, 500L)
        restored.flushNow()
        assertEquals(ProviderAnswer(200, 500L), UsageStore(usage, rates).providerAnswer())
        restored.observeProviderStreamAnswer(true, 600L)
        restored.flushNow()
        assertEquals(ProviderAnswer(null, 600L, true), UsageStore(usage, rates).providerAnswer())
        assertNull(store.readRateLimit(), "an answer is not a quota observation")
    }

    @Test
    fun `an unattributed head answer never becomes a credential observation on a read`(@TempDir tmp: Path) {
        val usage = tmp.resolve("usage.json")
        val rates = tmp.resolve("rates.json")
        val before = UsageStore(usage, rates)
        before.observeProviderAnswer(403, 100L)
        before.flushNow()
        val restored = UsageStore(usage, rates)
        val token = "synthetic unanswered login"
        val auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = error("a read cannot acquire credentials")
            override suspend fun refresh(): Credentials = error("a read cannot refresh credentials")
            override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
            override fun observedCredentialKey(): String? = CredentialKey.fromCredentials(Credentials.Bearer(token))
        }

        assertNull(restored.providerAnswer(auth), "the legacy head answer has no proved credential owner")
        assertEquals(ProviderAnswer(403, 100L), restored.unscopedProviderAnswer())
        val file = rates.resolveSibling("${rates.fileName}.provider-answer")
        val serialized = Files.readString(file)
        assertTrue(!serialized.contains(token) && !serialized.contains(requireNotNull(auth.observedCredentialKey())))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
        restored.observeProviderAnswer(auth, 200, 200L)
        assertNull(restored.unscopedProviderAnswer(), "a proved answer retires the unattributed fallback")
        assertEquals(200, restored.providerAnswer(auth)?.status)
    }

    @Test
    fun `a credential refusal survives restart but never follows a replacement file`(@TempDir tmp: Path) {
        val file = tmp.resolve("synthetic-login.json")
        Files.writeString(file, "synthetic first login")
        val auth = object : RefreshableAuthProvider, AccountCredentialIdentitySource {
            override suspend fun credentials(): Credentials = error("diagnostics must not resolve credentials")
            override suspend fun refresh(): Credentials = error("diagnostics must not refresh credentials")
            override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
            override fun credentialIdentity() = CredentialFileEvidenceReader.read(file).identity
            override fun observedCredentialKey(): String? =
                CredentialKey.fromCredentials(Credentials.Bearer(Files.readString(file)))
        }
        val usage = tmp.resolve("usage.json")
        val rates = tmp.resolve("rates.json")
        val store = UsageStore(usage, rates)
        store.observeProviderAnswer(auth, 403, 100L)
        store.flushNow()
        val restored = UsageStore(usage, rates)
        assertEquals(403, restored.providerAnswer(auth)?.status, "Accounts and Models retain the same answer")
        Files.writeString(file, "synthetic replacement login")
        val unansweredKey = requireNotNull(auth.observedCredentialKey())
        assertNull(restored.providerAnswer(auth), "a credential-file replacement has never answered")
        val snapshot = rates.resolveSibling("${rates.fileName}.provider-answer")
        val serialized = Files.readString(snapshot)
        assertTrue(!serialized.contains("synthetic first login") && !serialized.contains("synthetic replacement login"))
        assertTrue(!serialized.contains(unansweredKey), "a peek never persists an unanswered credential digest")
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(snapshot))
    }

    @Test
    fun `a newer WebSocket acceptance clears only its own credential's HTTP refusal`(@TempDir tmp: Path) {
        val store = UsageStore(tmp.resolve("usage.json"), tmp.resolve("rates.json"))
        val first = ClientAuthProvider("first")
        val second = ClientAuthProvider("second")
        store.observeProviderAnswer(first, 403, 100L)
        store.observeProviderAnswer(second, 403, 100L)
        TurnStreamAnswers(store).observed(true, 200L, first, null)
        assertEquals(true, store.providerAnswer(first)?.accepted)
        assertNull(store.providerAnswer(first)?.status, "a WebSocket acceptance is not an HTTP 200")
        assertEquals(403, store.providerAnswer(second)?.status, "another login was not accepted")
    }

    @Test
    fun `a delayed WebSocket answer stays with the sent credential across rotation and restart`(@TempDir tmp: Path) {
        var token = "synthetic sent login"
        val auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = error("observation must not resolve credentials")
            override suspend fun refresh(): Credentials = error("observation must not refresh credentials")
            override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
            override fun observedCredentialKey(): String? = CredentialKey.fromCredentials(Credentials.Bearer(token))
        }
        val usage = tmp.resolve("usage.json")
        val rates = tmp.resolve("rates.json")
        val store = UsageStore(usage, rates)
        val sentKey = auth.observedCredentialKey()
        store.observeProviderAnswer(auth, 403, 100L, credentialKey = sentKey)
        token = "synthetic replacement login"
        TurnStreamAnswers(store).observed(true, 200L, auth, sentKey)
        assertNull(store.providerAnswer(auth), "a late acceptance cannot verify the replacement")
        store.flushNow()
        val restored = UsageStore(usage, rates)
        assertNull(restored.providerAnswer(auth), "the unanswered replacement is still unknown after restart")
        token = "synthetic sent login"
        assertEquals(ProviderAnswer(null, 200L, true), restored.providerAnswer(auth))
        TurnStreamAnswers(restored).observed(false, 150L, auth, sentKey)
        assertEquals(ProviderAnswer(null, 200L, true), restored.providerAnswer(auth), "an older refusal cannot win")
    }

    @Test
    fun `credential answers stay independent and only a named quota refusal qualifies`(@TempDir tmp: Path) {
        val store = UsageStore(tmp.resolve("usage.json"), tmp.resolve("rates.json"))
        val first = ClientAuthProvider("first")
        val second = ClientAuthProvider("second")
        store.observeProviderAnswer(first, 403, 100L)
        store.observeProviderAnswer(second, 200, 200L)
        assertEquals(403, store.providerAnswer(first)?.status, "another login's success cannot clear this refusal")
        assertEquals(200, store.providerAnswer()?.status, "Models reads the same owner's head-wide latest answer")
        for (status in listOf(429, 500, 503, 200)) {
            store.observeProviderAnswer(first, status, 300L + status)
            assertEquals(false, store.providerAnswer(first)?.refused, "an ordinary $status is not a login refusal")
        }
        store.observeProviderAnswer(first, 429, 1000L, quotaRefused = true)
        assertEquals(true, store.providerAnswer(first)?.refused)
        store.observeProviderAnswer(first, 200, 900L)
        assertEquals(429, store.providerAnswer(first)?.status, "late older replies do not change the newest answer")
        store.observeProviderAnswer(first, 200, 1100L)
        assertEquals(false, store.providerAnswer(first)?.refused)
        assertNull(store.providerAnswer(ClientAuthProvider("replacement")), "no answer belongs to a replacement owner")
    }

    @Test
    fun `a response burst stays nonblocking and coalesces writes while disk persistence is held`(@TempDir tmp: Path) {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val answers = ProviderAnswers(
            RateLimitFile(tmp.resolve("synthetic-answer.json")),
            ProviderAnswerSink {
                if (writes.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
            },
        )
        Executors.newFixedThreadPool(2).use { workers ->
            answers.record(ProviderAnswer(200, 1L))
            val writing = workers.submit { answers.flush() }
            try {
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                workers.submit { repeat(1000) { answers.record(ProviderAnswer(403, 2L + it)) } }
                    .get(15, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, writes.get(), "no response waits for or performs a disk write")
                assertEquals(ProviderAnswer(403, 1001L), answers.snapshot())
            } finally {
                release.countDown()
            }
            writing.get(5, java.util.concurrent.TimeUnit.SECONDS)
            answers.flush()
            answers.flush()
            assertEquals(2, writes.get(), "one held write plus one latest snapshot for the whole burst")
        }
    }

    @Test
    fun `warn - ratelimit signal has priority and bounds`() {
        val ninety = UsageWarnPolicy.computeUsageWarn(ratelimit = RateLimitState(1000, 100, "6m0s"), warnPct = 80)
        assertEquals("warn", ninety.level)
        assertEquals(90, ninety.pct)
        assertEquals("ratelimit", ninety.source)
        assertEquals("6m0s", ninety.reset)
        assertEquals("critical", UsageWarnPolicy.computeUsageWarn(ratelimit = RateLimitState(1000, 0, null)).level)
        assertEquals("critical", UsageWarnPolicy.computeUsageWarn(ratelimit = RateLimitState(1000, 15, null)).level)
        assertEquals("ok", UsageWarnPolicy.computeUsageWarn(ratelimit = RateLimitState(1000, 500, null)).level)
        // ratelimit present but incomplete -> falls through to tokens5h
        assertEquals(
            "tokens5h",
            UsageWarnPolicy.computeUsageWarn(
                outputTokens5h = 10,
                ratelimit = RateLimitState(null, null, null),
                warnTokens5h = 100,
            ).source,
        )
    }

    @Test
    fun `warn - tokens5h fallback thresholds and none`() {
        assertEquals("ok", UsageWarnPolicy.computeUsageWarn(outputTokens5h = 10, warnTokens5h = 100).level)
        assertEquals("warn", UsageWarnPolicy.computeUsageWarn(outputTokens5h = 85, warnTokens5h = 100).level)
        assertEquals("critical", UsageWarnPolicy.computeUsageWarn(outputTokens5h = 120, warnTokens5h = 100).level)
        assertEquals(100, UsageWarnPolicy.computeUsageWarn(outputTokens5h = 120, warnTokens5h = 100).pct)
        val none = UsageWarnPolicy.computeUsageWarn(outputTokens5h = 999_999, warnTokens5h = 0)
        assertEquals("ok", none.level)
        assertEquals("none", none.source)
    }

    // A search round re-POSTs the WHOLE conversation (tool_search_call/output appended to input),
    // so it obeys the exact same RoundUsage law fold/re-anchor rounds do: input/cached are this
    // round's OWN reading (last-round-wins), never summed — an inflated prompt count would fire
    // Claude Code's context bar / autocompact early, the regression this law prevents.
    @Test
    fun `a search round obeys the RoundUsage law - last-round input cached, summed output reasoning`() {
        var acc = RoundUsage()
        acc = acc.plusRound(Usage(inputTokens = 1000, outputTokens = 50, cachedTokens = 800, reasoningTokens = 20))
        acc = acc.plusRound(Usage(inputTokens = 1500, outputTokens = 30, cachedTokens = 1200, reasoningTokens = 10))
        val usage = acc.toUsage()
        assertEquals(1500, usage.inputTokens, "last round's input wins - never summed across rounds")
        assertEquals(1200, usage.cachedTokens, "last round's cached wins")
        assertEquals(80, usage.outputTokens, "output accrues per round")
        assertEquals(30, usage.reasoningTokens, "reasoning accrues per round")
    }

    // The law keeps the context honest; billing needs every round. Each round re-POSTed the whole
    // conversation and the vendor billed it as a request of its own, so the superseded round rides on
    // as an absorbed round instead of vanishing.
    @Test
    fun `a superseded round stays billed as a request of its own`() {
        val first = Usage(inputTokens = 1000, outputTokens = 50, cachedTokens = 800, cacheWrite = CacheWrite(100))
        val second = Usage(inputTokens = 1500, outputTokens = 30, cachedTokens = 1200)
        val third = Usage(outputTokens = 5, reported = setOf(UsageField.OUTPUT))
        val usage = RoundUsage().plusRound(first).plusRound(second).plusTerminal(third).toUsage()
        val firstRound = AbsorbedRounds(rounds = 1, inputTokens = 1000, cachedTokens = 800, cacheWriteTokens = 100)
            .copy(outputTokens = 50)
        val secondRound = AbsorbedRounds(rounds = 1, inputTokens = 1500, cachedTokens = 1200, outputTokens = 30)
        assertEquals(firstRound + secondRound, usage.absorbed, "both known requests are billed once")
        assertEquals(0, usage.inputTokens, "the terminal's input is unreported")
        assertEquals(1500, usage.origin.clientContext?.inputTokens, "the prior context rides outside billing")
        assertEquals(85, usage.outputTokens, "output accrues per round")
    }

    @Test
    fun `payload - aliases, cached detail, and the non-standard context fields`() {
        val usage = usageJson.from(
            obj("""{"prompt_tokens":100,"completion_tokens":7,"input_tokens_details":{"cached_tokens":60}}"""),
        )
        assertEquals(100, usage.inputTokens)
        assertEquals(7, usage.outputTokens)
        assertEquals(60, usage.cacheReadInputTokens)
        val payload = hud.buildUsagePayload(usage, contextWindow = 272_000)
        assertEquals("100", payload["input_tokens"]?.jsonPrimitive?.content)
        assertEquals("272000", payload["context_window"]?.jsonPrimitive?.content)
        assertEquals("272000", payload["context_window_size"]?.jsonPrimitive?.content)
        val pct = payload["used_percentage"]?.jsonPrimitive?.content?.toDouble() ?: 0.0
        assertTrue(pct > 0.058 && pct < 0.06, "used pct = $pct") // 160/272000*100
        assertNull(hud.buildUsagePayload(usage, contextWindow = null)["context_window"])
    }

    @Test
    fun `payload - the cache write is split into its five-minute and hour parts, which add up to the write`() {
        fun split(usage: TurnUsage): List<String?> {
            val payload = hud.buildUsagePayload(usage, contextWindow = 272_000)
            val parts = payload["cache_creation"]?.jsonObject
            return listOf(
                payload["cache_creation_input_tokens"]?.jsonPrimitive?.content,
                parts?.get("ephemeral_5m_input_tokens")?.jsonPrimitive?.content,
                parts?.get("ephemeral_1h_input_tokens")?.jsonPrimitive?.content,
            )
        }
        // Anthropic's own split, passed on (desktop-full, df-wire-answers)
        assertEquals(listOf("100", "60", "40"), split(TurnUsage(10, 2, 100, 0, cacheCreationHourlyTokens = 40)))
        // a provider that does not split its writes: all five-minute, as splice charges it
        assertEquals(listOf("100", "100", "0"), split(TurnUsage(10, 2, 100, 0)))
        // no write at all still says both parts, as zeros
        assertEquals(listOf("0", "0", "0"), split(TurnUsage(10, 2, 0, 0)))
    }

    @Test
    fun `payload - integral used_percentage serializes bare, JS-number parity`() {
        // The migration oracle byte-compares our SSE against the legacy Node reference, and
        // JSON.stringify prints an integral double bare ("0", never "0.0"). CX-19 replay
        // 2026-08-07: every streaming fixture diverged at exactly this byte.
        val zero = usageJson.from(obj("""{"input_tokens":0,"output_tokens":0}"""))
        val payload = hud.buildUsagePayload(zero, contextWindow = 272_000)
        assertEquals("0", payload["used_percentage"]?.jsonPrimitive?.content)
        val full = usageJson.from(obj("""{"input_tokens":136000,"output_tokens":0}"""))
        assertEquals(
            "50",
            hud.buildUsagePayload(full, contextWindow = 272_000)["used_percentage"]?.jsonPrimitive?.content,
        )
        val frac = usageJson.from(obj("""{"input_tokens":160,"output_tokens":0}"""))
        val content = hud.buildUsagePayload(frac, contextWindow = 272_000)["used_percentage"]?.jsonPrimitive?.content
        assertTrue(content!!.startsWith("0.0588"), "non-integral stays decimal: $content")
        // Below 1e-3 the JVM flips to E-notation where JS stays decimal — the basic fixture's
        // exact value (1 input token against the 272k default window).
        val tiny = usageJson.from(obj("""{"input_tokens":1,"output_tokens":0}"""))
        assertEquals(
            "0.0003676470588235294",
            hud.buildUsagePayload(tiny, contextWindow = 272_000)["used_percentage"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `output clamp - over clamps with the log line, under passes, null max passes`() {
        val logs = mutableListOf<String>()
        val clamp = OutputClampPolicy.makeOutputClamp(
            32_000,
            compact = false,
            headTag = "codex-proxy",
            log = { logs.add(it) },
        )
        assertEquals(32_000, clamp(200_000))
        assertTrue(logs.single().contains("output_tokens 200000 > client max_tokens 32000 compact=false"))
        assertEquals(10, clamp(10))
        val noMax = OutputClampPolicy.makeOutputClamp(null, compact = false, headTag = "t", log = { logs.add(it) })
        assertEquals(999_999, noMax(999_999))
    }

    @Test
    fun `usage store - 5h window prunes, sums, and same-instance ratelimit round-trips`(@TempDir tmp: Path) {
        var now = 10_000_000_000L
        val store = UsageStore(tmp.resolve("codex-usage.json"), tmp.resolve("codex-ratelimit.json"), clock = { now })
        store.appendOutputTokens(100)
        now += 1_000
        store.appendOutputTokens(50)
        // jump past the 5h window: the next append prunes both old entries
        now += 5 * 60 * 60 * 1000L
        store.appendOutputTokens(7)
        store.flushNow()
        val state = store.readState()
        assertEquals(1, state.entries)
        assertEquals(7, state.outputTokens5h)
        assertEquals(5, state.windowHours)

        store.persistRateLimit { name ->
            mapOf(
                "x-ratelimit-limit-tokens" to "5000",
                "x-ratelimit-remaining-tokens" to "1200",
                "x-ratelimit-reset-tokens" to "6m0s",
            )[name]
        }
        val rl = store.readRateLimit()!!
        assertEquals(5000, rl.limitTokens)
        assertEquals(1200, rl.remainingTokens)
        assertEquals("6m0s", rl.resetTokens)
        // absent limit header -> no-op (file unchanged)
        store.persistRateLimit { null }
        assertEquals(5000, store.readRateLimit()!!.limitTokens)
    }

    @Test
    fun `ratelimit persistence is durable across a fresh store and coalesces to the final value`(@TempDir tmp: Path) {
        // review gap J (core): the round-trip above reads from the SAME instance, so pending in-memory
        // state could satisfy it without anything reaching disk. Prove a FRESH store reads the persisted
        // headers, and that a burst of writes with no explicit flush between them coalesces to the LAST
        // value on disk (latest-wins). The scheduler/file-lane race bullets need an injectable seam
        // UsageStore does not expose (process-global AsyncFileIo) and remain out of scope here.
        val usageFile = tmp.resolve("usage.json")
        val rateFile = tmp.resolve("ratelimit.json")
        fun headers(limit: String, remaining: String, reset: String): (String) -> String? = { name ->
            mapOf(
                "x-ratelimit-limit-tokens" to limit,
                "x-ratelimit-remaining-tokens" to remaining,
                "x-ratelimit-reset-tokens" to reset,
            )[name]
        }
        val store = UsageStore(usageFile, rateFile)
        // A burst of successive updates before any explicit flush — latest must win.
        store.persistRateLimit(headers("5000", "4000", "6m0s"))
        store.persistRateLimit(headers("5000", "2500", "4m0s"))
        store.persistRateLimit(headers("5000", "900", "2m0s"))
        store.flushNow()

        val fresh = UsageStore(usageFile, rateFile).readRateLimit()!!
        assertEquals(5000, fresh.limitTokens)
        assertEquals(900, fresh.remainingTokens, "a burst must coalesce to the final value, on disk")
        assertEquals("2m0s", fresh.resetTokens)
    }

    // DR-127: flushRateLimit consumed the pending payload with getAndSet(null) BEFORE the disk
    // write could fail, so a throwing writer discarded the NEWEST rate-limit state with no log
    // and no retention — statusline/HUD served the stale older snapshot until the next round
    // carried headers. The sibling UsageRingFile.persistSnapshot keeps memory state and logs a
    // failure streak; this pins the same contract for the ratelimit lane.
    @Test
    fun `a failing ratelimit write retains the payload for the next flush`(@TempDir tmp: Path) {
        val roDir = tmp.resolve("ro")
        Files.createDirectories(roDir)
        val rateFile = roDir.resolve("ratelimit.json")
        val store = UsageStore(tmp.resolve("usage.json"), rateFile)
        store.persistRateLimit { name ->
            mapOf(
                "x-ratelimit-limit-tokens" to "5000",
                "x-ratelimit-remaining-tokens" to "1200",
                "x-ratelimit-reset-tokens" to "6m0s",
            )[name]
        }
        Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("r-x------"))
        try {
            store.flushNow()
            val retained = store.readRateLimit()
            assertEquals(
                1200,
                retained?.remainingTokens,
                "the failed write must not consume the newest snapshot",
            )
        } finally {
            Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("rwx------"))
        }
        store.flushNow()
        val fresh = UsageStore(tmp.resolve("usage.json"), rateFile).readRateLimit()
        assertEquals(1200, fresh?.remainingTokens, "the retained payload must land on disk once the writer recovers")
    }

    @Test
    fun `concurrent completions aggregate and restart without lost usage`(@TempDir tmp: Path) {
        val usageFile = tmp.resolve("usage.json")
        val rateFile = tmp.resolve("ratelimit.json")
        val now = 20_000_000_000L
        val store = UsageStore(usageFile, rateFile, clock = { now })
        val pool = Executors.newFixedThreadPool(8)
        repeat(200) { pool.submit { store.appendOutputTokens(3) } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
        store.flushNow()

        assertEquals(600, store.readState().outputTokens5h)
        assertEquals(1, store.readState().entries, "same-minute turns should persist as one bounded bucket")
        val restarted = UsageStore(usageFile, rateFile, clock = { now })
        assertEquals(600, restarted.readState().outputTokens5h)
        assertEquals(1, restarted.readState().entries)
    }
}

/** The proxy seam that gives a picker row a window the CLIENT has no way to represent.
 *
 * Claude Code resolves a context window two ways only — `/\[1m\]/i` on the id -> 1e6, else the one
 * process-wide CLAUDE_CODE_MAX_CONTEXT_TOKENS, which the launch plants as the pinned row's window. It
 * compacts on `(input + cache_creation + cache_read) / window`, and splice writes that numerator,
 * which is every declared window's only possible source. These pin that the scale actually reaches
 * the payload, keyed on the RAW picker id (two rows can share one upstream id).
 */
class UsageScalingTest {

    private val wiring = TurnWiring()

    private val xai = ModelCatalog(
        discoveryPrefix = "claude-grok--",
        models = listOf(
            ModelEntry(id = "grok-4.6", contextWindow = 256_000),
            ModelEntry(id = "grok-4.6[500k]", contextWindow = 500_000),
            ModelEntry(id = "grok-4.3[1m]", contextWindow = 1_000_000),
        ),
        defaultContextWindow = 256_000,
        pinnedModel = "grok-4.6",
    )

    private fun payload(model: String, input: Long, cached: Long) =
        wiring.usagePayloadBuilder(model, WindowUsage(xai).of(model, ClientWindow.Stated(256_000)))(
            Usage(input, 7, cached),
        )

    @Test
    fun `codex reserve scales every input bucket while output stays raw`() {
        val codex = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(ModelEntry("gpt-5.6-luna", contextWindow = 272_000)),
            defaultContextWindow = 272_000,
            pinnedModel = "gpt-5.6-luna",
            windows = CatalogWindows(
                compactionReserveDefaults = CompactionReserveDefaults { _, _ ->
                    CompactionReserve(7_830, 31_791) // luna's calibrated row
                },
            ),
        )
        // With an explicit 200k client window: C=200k gives T=153k. W=272k minus luna's clean growth p99 7830
        // and generation p99 31791 leaves 232379. Without client-window evidence, no hardcoded 200k is assumed.
        val factor = 153_000.0 / (272_000 - 39_621)
        val model = codex.wrap("gpt-5.6-luna")
        val p = wiring.usagePayloadBuilder(model, WindowUsage(codex).of(model, ClientWindow.Stated(200_000)))(
            Usage(inputTokens = 100_000, outputTokens = 7, cachedTokens = 60_000, cacheWrite = CacheWrite(20_000)),
        )
        assertEquals((20_000 * factor).toLong(), p["input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals((20_000 * factor).toLong(), p["cache_creation_input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals((60_000 * factor).toLong(), p["cache_read_input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(7, p["output_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(272_000L, WindowUsage(codex).of(model, ClientWindow.Hint()).contextWindow)
    }

    @Test
    fun `a legacy client_model never fabricates a hardcoded 1M or 200k window`() {
        val model = "presented"
        for (presentedAs in listOf("claude-opus-5-5", "claude-mythos-preview", "claude-sonnet-4-6")) {
            val catalog = xai.copy(
                models = listOf(ModelEntry(model, contextWindow = 500_000, clientModel = presentedAs)),
            )
            val sizing = WindowUsage(catalog).of(model, ClientWindow.Hint())
            val payload = wiring.usagePayloadBuilder(model, sizing)(Usage(100_000, 7, 0))
            assertEquals(100_000L, payload["input_tokens"]?.jsonPrimitive?.content?.toLong(), presentedAs)
            assertEquals(500_000L, payload["context_window_size"]?.jsonPrimitive?.content?.toLong(), presentedAs)
        }
    }

    @Test
    fun `an open catalog reports raw usage before a session window is learned`() {
        val model = "claude-opus-5-5"
        val catalog = ModelCatalog(
            discoveryPrefix = "claude-open--",
            models = emptyList(),
            defaultContextWindow = 1_000_000,
            client = ClientModelPolicy(open = true),
        )
        val sizing = WindowUsage(catalog).of(model, ClientWindow.Stated(200_000))
        val payload = wiring.usagePayloadBuilder(model, sizing)(Usage(100_000, 7, 0))
        assertEquals(100_000L, payload["input_tokens"]?.jsonPrimitive?.content?.toLong())
    }

    @Test
    fun `a scaled row logs its factor once across turns and an exact row logs nothing`() {
        val logged = mutableListOf<String>()
        val wiring = TurnWiring(LogSink { logged += it })
        repeat(2) {
            val model = "grok-4.6[500k]"
            val builder = wiring.usagePayloadBuilder(model, WindowUsage(xai).of(model, ClientWindow.Stated(256_000)))
            builder(Usage(1_000, 7, 200))
            builder(Usage(2_000, 7, 200))
        }
        assertEquals(1, logged.count { it.contains("client-scaled") }, "one line per factor, got $logged")
        assertTrue(logged.single().contains("grok-4.6[500k]"), "the line names the row: $logged")
        assertTrue(logged.single().contains("stated by the request"), "the line names its source: $logged")

        val exact = mutableListOf<String>()
        val model = "grok-4.3[1m]"
        val usage = WindowUsage(xai).of(model, ClientWindow.Stated(1_000_000))
        TurnWiring(LogSink { exact += it }).usagePayloadBuilder(model, usage)(Usage(1_000, 7, 200))
        assertTrue(exact.isEmpty(), "an exact row (declared 1e6 = the client's 1e6) must not log, got $exact")
    }

    @Test
    fun `the pinned row rides raw - the launch env IS its declared 256k`() {
        // The launch plants the pinned row's window, so on that row the client's numbers are the
        // real ones: real 100k of a 256k row reads as 39.06% of the client's 256k, unscaled. A TOML
        // window edit still reaches a running process through the window it reports on its
        // status line (the session-window tests below), never through a guessed constant.
        val p = payload("grok-4.6", input = 100_000, cached = 40_000)
        assertEquals(60_000, p["input_tokens"]?.jsonPrimitive?.content?.toLong(), "100k - 40k, raw")
        assertEquals(40_000, p["cache_read_input_tokens"]?.jsonPrimitive?.content?.toLong(), "raw")
        assertEquals(256_000, p["context_window"]?.jsonPrimitive?.content?.toLong(), "what the client uses")
        assertEquals("39.0625", p["used_percentage"]?.jsonPrimitive?.content, "100k of the row's own 256k")
    }

    @Test
    fun `a 500k row halves the reported counts so it compacts at a REAL 500k`() {
        // The client believes 256k. Real 250k of context must read as 128k (50.0%), so the bar
        // fills at real 500k. Selectable live from /model.
        val p = payload("grok-4.6[500k]", input = 250_000, cached = 0)
        assertEquals(128_000, p["input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(256_000, p["context_window"]?.jsonPrimitive?.content?.toLong(), "what the client uses")
        assertEquals("50", p["used_percentage"]?.jsonPrimitive?.content, "half of the row's own 500k")
    }

    // The scaled case above pins cached = 0 and the cache-bearing case is on the UNSCALED row, so
    // nothing pinned how cache_read behaves under scaling — and with prompt caching on, essentially
    // every real turn carries non-zero cached tokens, making the untested combination the production
    // shape rather than an edge case (review 2026-08-28, PR 99). BOTH terms scale, deliberately: the
    // ratio Claude Code compacts on is (input + cache_read)/window, so scaling only one half would
    // report 250k of real context as 69% of the client's 256k instead of the true 50%, and the row's
    // whole reason for existing is that that percentage is honest against ITS window. Scaled only
    // one half, 250k real on a 500k row would read 76.8k+100k = 69% of 256k instead of the true 50%.
    @Test
    fun `cache_read scales with input, so the compaction ratio is unchanged by the cached split`() {
        val p = payload("grok-4.6[500k]", input = 250_000, cached = 100_000)
        assertEquals(76_800, p["input_tokens"]?.jsonPrimitive?.content?.toLong(), "(250k - 100k) x 0.512")
        assertEquals(51_200, p["cache_read_input_tokens"]?.jsonPrimitive?.content?.toLong(), "100k x 0.512")
        assertEquals("50", p["used_percentage"]?.jsonPrimitive?.content, "same 50% as the cached=0 case")
    }

    @Test
    fun `output tokens are never scaled - they are not part of the context total`() {
        assertEquals(7, payload("grok-4.6[500k]", 250_000, 0)["output_tokens"]?.jsonPrimitive?.content?.toLong())
    }

    @Test
    fun `a 1m row rides Claude Code's own hook and is reported exactly`() {
        val model = "grok-4.3[1m]"
        val p = wiring.usagePayloadBuilder(model, WindowUsage(xai).of(model, ClientWindow.Stated(1_000_000)))(
            Usage(400_000, 7, 0),
        )
        assertEquals(400_000, p["input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(1_000_000, p["context_window"]?.jsonPrimitive?.content?.toLong())
    }

    // DR-41c: the ring's read side logged both its degradations while the persist side dropped a
    // failing write with no trace — the 5h window silently became memory-only until restart forgot
    // it. One line per failure STREAK (persist runs per usage event; a full disk must not
    // firehose), reset by the next success.
    @Test
    fun `a failing usage persist logs once per streak and re-arms after success`(@TempDir dir: Path) {
        // A read-only parent denies the staged temp file (writeAtomic0600 repairs a MISSING parent,
        // so absence is not an injection — denial is).
        val usageFile = dir.resolve("usage.json")
        val log = mutableListOf<String>()
        val ring = splice.head.usage.UsageRingFile(usageFile, UsageWriteLock(), LogSink { log += it })
        val denied = PosixFilePermissions.fromString("r-x------")
        val writable = PosixFilePermissions.fromString("rwx------")
        Files.setPosixFilePermissions(dir, denied)
        try {
            ring.persistSnapshot(listOf(kotlinx.serialization.json.buildJsonObject { }), version = 1)
            ring.persistSnapshot(listOf(kotlinx.serialization.json.buildJsonObject { }), version = 2)
            assertEquals(1, log.count { it.contains("persist FAILED") }, "one warning in first streak: $log")

            Files.setPosixFilePermissions(dir, writable)
            ring.persistSnapshot(listOf(kotlinx.serialization.json.buildJsonObject { }), version = 3)
            assertTrue(Files.exists(usageFile), "the recovery write must succeed before the next streak")

            Files.setPosixFilePermissions(dir, denied)
            ring.persistSnapshot(listOf(kotlinx.serialization.json.buildJsonObject { }), version = 4)
        } finally {
            Files.setPosixFilePermissions(dir, writable)
        }

        assertEquals(2, log.count { it.contains("persist FAILED") }, "success must re-arm the warning: $log")
    }

    // DR-58: the read-gate twin of DR-41c. A usage file behind a symlink whose target parent loses
    // read (a permissions blip) is PRESENT but inaccessible; the old Files.exists gate FOLLOWED the
    // link, read false, and returned empty with no log — the user's real 5h spend vanished from the
    // HUD silently. Direct-read reaches the AccessDenied and logs it; quiet empty is ONLY proven
    // absence (NoSuchFile with no NOFOLLOW entry — a dangling link logs, see its own arm below).
    @Test
    fun `an inaccessible usage file logs the read failure, not a silent empty`(@TempDir dir: Path) {
        val externalDir = Files.createDirectories(dir.resolve("external"))
        val target = Files.writeString(externalDir.resolve("usage.json"), "[]")
        val link = dir.resolve("usage.json").also { Files.createSymbolicLink(it, target) }
        Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("---------"))
        val log = mutableListOf<String>()
        val ring = splice.head.usage.UsageRingFile(link, UsageWriteLock(), LogSink { log += it })
        try {
            assertTrue(ring.readEntriesFromDisk().isEmpty(), "an unreadable ring degrades to empty")
            assertEquals(
                1,
                log.count { it.contains("unreadable") && it.contains("5h window reset") },
                "an inaccessible usage file must log the drop, not read as silent absence: $log",
            )
        } finally {
            Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("rwx------"))
        }
    }

    // DR-58 companion (NEVER-BELOW-STATUS-QUO): a genuinely-absent usage file is the quiet first-run
    // empty — NoSuchFile AND no path entry is the one shape that must not warn. Guards the
    // direct-read from over-correcting into a log-everything firehose on the common cold-start path.
    @Test
    fun `a genuinely absent usage file reads empty and quiet`(@TempDir dir: Path) {
        val log = mutableListOf<String>()
        val ring = splice.head.usage.UsageRingFile(dir.resolve("nope.json"), UsageWriteLock(), LogSink { log += it })
        assertTrue(ring.readEntriesFromDisk().isEmpty())
        assertTrue(log.isEmpty(), "genuine first-run absence must not warn: $log")
    }

    // DR-58 (codex class law): the usage file sits DIRECTLY under a dir whose search bit is gone —
    // no symlink. Any exists() pre-gate reads false through the untraversable parent; only the
    // direct read reaches the AccessDenied and logs the window reset.
    @Test
    fun `an untraversable usage-file parent logs the read failure`(@TempDir dir: Path) {
        val externalDir = Files.createDirectories(dir.resolve("external"))
        val file = Files.writeString(externalDir.resolve("usage.json"), "[]")
        Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("---------"))
        val log = mutableListOf<String>()
        val ring = splice.head.usage.UsageRingFile(file, UsageWriteLock(), LogSink { log += it })
        try {
            assertTrue(ring.readEntriesFromDisk().isEmpty())
            assertEquals(1, log.count { it.contains("unreadable") }, "parent denial must log: $log")
        } finally {
            Files.setPosixFilePermissions(externalDir, PosixFilePermissions.fromString("rwx------"))
        }
    }

    // DR-58 (codex class law): a DANGLING usage symlink throws NoSuch on read, but the entry exists
    // — the ring's disk lane broke, which is not a quiet first run. exists(NOFOLLOW) disambiguates
    // the caught NoSuch only; unconditional NoSuch->quiet would silently reset the 5h window.
    @Test
    fun `a dangling usage symlink logs the read failure, not a quiet first run`(@TempDir dir: Path) {
        val link = dir.resolve("usage.json").also { Files.createSymbolicLink(it, dir.resolve("never-created")) }
        val log = mutableListOf<String>()
        val ring = splice.head.usage.UsageRingFile(link, UsageWriteLock(), LogSink { log += it })
        assertTrue(ring.readEntriesFromDisk().isEmpty())
        assertEquals(1, log.count { it.contains("unreadable") }, "a dangling ring link must log: $log")
    }
}

// 2026-09-05: a session divides by the env it was launched with for its whole life. The head learns
// that window from the session's status-line posts (ClientWindows) and scales THAT session's counts
// against it, so a window edited after its launch still compacts it at the row's real window — live,
// no relaunch — and never against a window its process does not have.
class SessionWindowUsageTest {

    private val xai = ModelCatalog(
        discoveryPrefix = "claude-grok--",
        models = listOf(
            ModelEntry(id = "grok-4.6", contextWindow = 256_000),
            ModelEntry(id = "grok-4.6[500k]", contextWindow = 500_000),
            ModelEntry(id = "grok-4.3[1m]", contextWindow = 1_000_000),
        ),
        defaultContextWindow = 256_000,
        pinnedModel = "grok-4.6",
    )

    private fun payload(model: String, input: Long, cached: Long, sessionWindow: Long?) =
        TurnWiring().usagePayloadBuilder(model, WindowUsage(xai).of(model, ClientWindow.Hint(sessionWindow)))(
            Usage(input, 7, cached),
        )

    @Test
    fun `a session's own window drives its scale and is what the payload declares`() {
        val p = payload("grok-4.6", input = 100_000, cached = 40_000, sessionWindow = 400_000)
        assertEquals(93_750, p["input_tokens"]?.jsonPrimitive?.content?.toLong(), "(100k - 40k) x 400k/256k")
        assertEquals(62_500, p["cache_read_input_tokens"]?.jsonPrimitive?.content?.toLong(), "40k x 400k/256k")
        assertEquals(400_000, p["context_window"]?.jsonPrimitive?.content?.toLong(), "the session's window")
        assertEquals("39.0625", p["used_percentage"]?.jsonPrimitive?.content, "100k of the row's own 256k")
    }

    @Test
    fun `a session already at the row's window rides raw and an unknown session is assumed on the launch env`() {
        val exact = payload("grok-4.6", input = 100_000, cached = 40_000, sessionWindow = 256_000)
        assertEquals(60_000, exact["input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(256_000, exact["context_window"]?.jsonPrimitive?.content?.toLong())
        val unknown = payload("grok-4.6", input = 100_000, cached = 40_000, sessionWindow = null)
        assertEquals(256_000, unknown["context_window"]?.jsonPrimitive?.content?.toLong(), "the pinned row's window")
        assertEquals(60_000, unknown["input_tokens"]?.jsonPrimitive?.content?.toLong(), "raw, never a guessed factor")
        assertEquals("39.0625", unknown["used_percentage"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a 1m row ignores the session window - the client sizes it from the id`() {
        val p = payload("grok-4.3[1m]", input = 100_000, cached = 0, sessionWindow = 400_000)
        assertEquals(100_000, p["input_tokens"]?.jsonPrimitive?.content?.toLong())
        assertEquals(1_000_000, p["context_window"]?.jsonPrimitive?.content?.toLong())
    }
}

// V4-248 (2026-09-25): the client's usage carries the upstream's prompt-cache WRITE. TurnWiring passed 0
// as cache_creation_input_tokens and left the write inside input_tokens, so every turn that wrote a
// prefix read to Claude Code as uncached input and no write: through v0.3.2 and 076113ac6 against a
// caching mock, turn 1 read "input 16,580, creation 0" where the upstream had reported those 16,580 as a
// write. Claude Code prices a write above plain input, and its transcript showed a cache that never
// wrote. The context total the client compacts on is the same either way.
class ClientCacheWriteTest {

    private val claude = ModelCatalog(
        discoveryPrefix = "claude-splice--",
        models = listOf(ModelEntry(id = "claude-opus-5-5", contextWindow = 200_000)),
        defaultContextWindow = 200_000,
        pinnedModel = "claude-opus-5-5",
    )

    // An env-governed row, unlike a "claude-" id whose window Claude Code takes from its own table: the
    // client believes the pinned row's 256k, so the 500k row's counts carry 256k/500k.
    private val grok = ModelCatalog(
        discoveryPrefix = "claude-grok--",
        models = listOf(
            ModelEntry(id = "grok-4.6", contextWindow = 256_000),
            ModelEntry(id = "grok-4.6[500k]", contextWindow = 500_000),
        ),
        defaultContextWindow = 256_000,
        pinnedModel = "grok-4.6",
    )

    private fun payload(catalog: ModelCatalog, model: String, usage: Usage) =
        TurnWiring().usagePayloadBuilder(
            model,
            WindowUsage(catalog).of(model, ClientWindow.Stated(catalog.clientLaunchWindow)),
        )(usage)

    private fun kotlinx.serialization.json.JsonObject.long(key: String) = this[key]?.jsonPrimitive?.content?.toLong()

    /** What Claude Code compacts on: input + cache_creation + cache_read. */
    private fun kotlinx.serialization.json.JsonObject.contextTotal() =
        listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens").sumOf { long(it) ?: 0 }

    @Test
    fun `a turn that writes the prefix reports the write as a write, never as input`() {
        val p = payload(
            claude,
            "claude-opus-5-5",
            Usage(inputTokens = 16_584, outputTokens = 7, cacheWrite = CacheWrite(16_580)),
        )
        assertEquals(4, p.long("input_tokens"), "16,584 minus the 16,580 written")
        assertEquals(16_580, p.long("cache_creation_input_tokens"), "the upstream's write, as a write")
        assertEquals(0, p.long("cache_read_input_tokens"))
        assertEquals(16_584, p.contextTotal(), "the context total is unchanged")
    }

    @Test
    fun `a turn that reads the prefix and writes its new tail reports all three buckets`() {
        val p = payload(
            claude,
            "claude-opus-5-5",
            Usage(inputTokens = 16_632, outputTokens = 7, cachedTokens = 16_580, cacheWrite = CacheWrite(48)),
        )
        assertEquals(4, p.long("input_tokens"), "16,632 minus 16,580 read minus 48 written")
        assertEquals(48, p.long("cache_creation_input_tokens"))
        assertEquals(16_580, p.long("cache_read_input_tokens"))
        assertEquals(16_632, p.contextTotal(), "the context total is unchanged")
    }

    @Test
    fun `a scaled row scales the write with the other buckets, so the total keeps its factor`() {
        // A write left unscaled would move the numerator the client compacts on.
        val p = payload(
            grok,
            "grok-4.6[500k]",
            Usage(inputTokens = 300_000, outputTokens = 7, cachedTokens = 200_000, cacheWrite = CacheWrite(60_000)),
        )
        assertEquals(20_480, p.long("input_tokens"), "(300k - 200k - 60k) x 256k/500k")
        assertEquals(30_720, p.long("cache_creation_input_tokens"), "60k x 256k/500k")
        assertEquals(102_400, p.long("cache_read_input_tokens"), "200k x 256k/500k")
        assertEquals(153_600, p.contextTotal(), "300k x 256k/500k, the factor the row carries")
        assertEquals(60, p.long("used_percentage"), "real 300k of the row's own 500k")
    }

    @Test
    fun `absent provider usage file seeds non-destructively from legacy head usage file`(@TempDir dir: Path) {
        val now = 1_700_000_000_000L
        val legacyFile = dir.resolve("claude-kimi-usage.json")
        val legacyRate = dir.resolve("claude-kimi-ratelimit.json")
        val legacy = UsageStore(legacyFile, legacyRate, clock = { now })
        legacy.appendOutputTokens(420L)
        legacy.flushNow()
        val legacyBefore = Files.readString(legacyFile)

        val providerFile = dir.resolve("kimi-usage.json")
        val providerRate = dir.resolve("kimi-ratelimit.json")
        // Simulate 0.6.4 flushing an empty [] array to the provider file on shutdown before 0.7.0 starts.
        Files.writeString(providerFile, "[]\n")
        val emptySeeded = UsageStore(providerFile, providerRate, clock = { now }, seedUsageFile = legacyFile)
        assertEquals(420L, emptySeeded.readState().outputTokens5h)
        assertEquals(1, emptySeeded.readState().entries)
        Files.delete(providerFile)

        val provider = UsageStore(providerFile, providerRate, clock = { now }, seedUsageFile = legacyFile)
        val retained = provider.readState()
        assertEquals(420L, retained.outputTokens5h)
        assertEquals(1, retained.entries)
        assertEquals(legacyBefore, Files.readString(legacyFile), "legacy file stays untouched")

        provider.appendOutputTokens(80L)
        provider.flushNow()
        val reopened = UsageStore(providerFile, providerRate, clock = { now }, seedUsageFile = legacyFile)
        assertEquals(500L, reopened.readState().outputTokens5h)
        assertEquals(legacyBefore, Files.readString(legacyFile), "legacy file still untouched after provider write")
    }
}
