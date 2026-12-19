// LaunchSpecFactory as a launched session sees it: the client's request timeout, tier map, model picker cache,
// pinned window, labels, sibling config dirs, and the statusline and session credentials (the turn key,
// never the management key). CLIENT_AUTH_KIND must stay equal to AuthKind.Client.wire.
package splice.app.head

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.auth.SignInPlanner
import splice.app.control.ControlAuth
import splice.app.control.controlServerFor
import splice.app.provider.HeadBuildInputs
import splice.app.provider.ProviderBuild
import splice.app.provider.UpstreamFaultPlan
import splice.client.ClaudeConfigMaterializer
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.HeadModel
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.turn.WatchdogBudget
import splice.core.util.EnvReader
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchOutcome
import splice.launch.recipe.LaunchService
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

class LaunchSpecClientAuthTest {

    @Test
    fun `CLIENT_AUTH_KIND stays equal to AuthKind Client wire`() {
        assertEquals(AuthKind.Client.wire, CLIENT_AUTH_KIND)
    }

    private fun factory(
        tmp: Path,
        topology: Topology = Topology(),
        mgmtKey: MgmtKey = MgmtKey(StatePaths(baseOverride = tmp)),
    ): LaunchSpecFactory {
        val statePaths = StatePaths(baseOverride = tmp)
        val signInPlanner = SignInPlanner()
        return LaunchSpecFactory(
            topology = topology,
            signInPlanner = signInPlanner,
            mgmtKey = mgmtKey,
            buildInputs = HeadBuildInputs(ConfigService(statePaths), signInPlanner),
        )
    }

    private fun build(tmp: Path, dialect: Dialect): ProviderBuild = ProviderBuild(
        key = "claude-splice",
        head = HeadConfig(
            provider = "anthropic",
            port = 3100,
            discoveryPrefix = "claude-splice--",
            pinnedModel = "m",
            claude = ClaudeWrapperConfig(command = "claude-splice", configDir = "$tmp/cfg"),
        ),
        // Synthetic divergent shape: ProviderAssembly rejects this registered tuple at runtime,
        // but direct factory tests can still construct it to pin resolved-flag ownership.
        providerCfg = ProviderConfig(
            dialect = dialect,
            baseUrl = "https://example.invalid",
            auth = AuthConfig(kind = CLIENT_AUTH_KIND),
        ),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-splice--",
            models = listOf(ModelEntry(id = "m", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
        ),
        faultPlan = UpstreamFaultPlan(
            watchdog = WatchdogBudget(60.seconds, 60.seconds, 600.seconds),
            loginCommand = "claude-splice login",
        ),
        cfg = ConfigService(StatePaths(baseOverride = tmp)).getConfig(),
    )

    // Failure-handling slice 5 (2026-10-27): a turn that meets a limit holds in its own request, up to seven days,
    // so the client's request timeout outlives the head's whole-turn cap (600 s here) and the longest hold together.
    // Every request names that timeout to the head in its wall header, so a hold fits inside it. #791: the recipe
    // names splice's own headers alone; the launcher puts the caller's before them in the shell (ShimHeadersTest), so
    // the daemon's own environment never stands in for the caller's.
    @Test
    fun `every launch plants a client timeout longer than the longest hold, and the wall`(@TempDir tmp: Path) {
        val built = factory(tmp).launchSpecFor(build(tmp, Dialect.OPENAI_RESPONSES), 3099, forwardClientAuth = false)
        val spec = built.copy(trees = HeadTrees(tmp.resolve(".claude-held")))
        val daemonOwn = "x-team: blue\nx-splice-client-wall-ms: 5"
        val service = LaunchService(
            ClaudeConfigMaterializer(tmp.resolve("home")),
            envReader = EnvReader { name -> daemonOwn.takeIf { name == "ANTHROPIC_CUSTOM_HEADERS" } },
        )

        val launched = service.launchOutcome(spec, emptyList(), dangerouslySkipPermissions = false)
        val env = (launched as LaunchOutcome.Ready).recipe.env

        val timeout = env.getValue("API_TIMEOUT_MS").toLong()
        assertTrue(timeout > 600_000L + 7.days.inWholeMilliseconds, "timeout $timeout")
        // #706: every request also names the window this process was launched with, since a resumed session id
        // can carry another launch's window in the head's registry.
        val window = env.getValue("CLAUDE_CODE_MAX_CONTEXT_TOKENS")
        val owner = env.getValue("SPLICE_FOREGROUND_OWNER")
        assertEquals(
            listOf(
                "x-splice-client-wall-ms: $timeout",
                "x-splice-client-window: $window",
                "x-splice-launch-owner: $owner",
            ),
            env.getValue("ANTHROPIC_CUSTOM_HEADERS").lines(),
        )
    }

    // PR #247 review, Oct 29 (security): a head that forwards the caller's own login and holds logins of its own
    // serves only a caller proven splice's. A session launched on it names the head's turn key in the launch proof
    // header, among its custom headers. A translated head's session, whose bearer is the turn key already, names
    // none. A proof an outer session passes down is dropped by the launcher (ShimHeadersTest).
    @Test
    fun `a session on a head that forwards its own login names the turn key as its proof, and no other`(
        @TempDir tmp: Path,
    ) {
        val mgmt = MgmtKey(StatePaths(baseOverride = tmp))
        val service = LaunchService(ClaudeConfigMaterializer(tmp.resolve("home")))
        val proofs = { forward: Boolean ->
            val spec = factory(tmp, mgmtKey = mgmt)
                .launchSpecFor(build(tmp, Dialect.ANTHROPIC_PASSTHROUGH), 3099, forwardClientAuth = forward)
                .copy(trees = HeadTrees(tmp.resolve(".claude-held")))
            val launched = service.launchOutcome(spec, emptyList(), dangerouslySkipPermissions = false)
            val headers = (launched as LaunchOutcome.Ready).recipe.env.getValue("ANTHROPIC_CUSTOM_HEADERS").lines()
            headers.filter { it.startsWith("x-splice-launch-proof", ignoreCase = true) }
        }

        assertEquals(listOf("x-splice-launch-proof: ${TurnKey(mgmt).get()}"), proofs(true))
        assertEquals(emptyList<String>(), proofs(false))
    }

    @Test
    fun `tier map reaches the launch spec without becoming a serving allowlist`(@TempDir tmp: Path) {
        val base = build(tmp, Dialect.OPENAI_CHAT)
        val tiers = mapOf("opus" to "m", "sonnet" to "m2", "haiku" to "m3")
        val head = base.listener.copy(modelSlots = tiers)
        val provider = base.providerCfg.copy(
            models = listOf("m", "m2", "m3", "m4").map { ModelEntry(it, contextWindow = 200_000) },
        )
        val ctx = base.copy(head = head, providerCfg = provider, catalog = provider.catalogFor(head))
        val spec = factory(tmp).launchSpecFor(ctx, 3099, forwardClientAuth = false)
        assertEquals(tiers, spec.models.tiers.byTier)
        assertEquals(listOf("m", "m2", "m3", "m4"), ctx.catalog.models.map { it.id })
    }

    @Test
    fun `model picker cache uses the effective per-head window`(@TempDir tmp: Path) {
        val declared = ModelEntry(id = "m", label = "Model", contextWindow = 256_000)
        val effective = declared.copy(contextWindow = 333_000)
        val base = build(tmp, Dialect.ANTHROPIC_PASSTHROUGH)
        val ctx = base.copy(
            providerCfg = base.providerCfg.copy(models = listOf(declared)),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-splice--",
                models = listOf(effective),
                defaultContextWindow = effective.contextWindow,
            ),
        )

        val spec = factory(tmp).launchSpecFor(ctx, 3099, forwardClientAuth = true)
        val cachedWindow = spec.models.modelOptionsCache.jsonArray.single().jsonObject
            .getValue("context_window").jsonPrimitive.long

        assertEquals(333_000, cachedWindow)
    }

    // The pinned row's window rides into the spec as a Long (an Int overflow regression). For one
    // morning on 2026-09-05 the spec carried a constant 1e6 instead, so that a TOML window edit
    // would reach a running session — and every session launched before it was scaled 2.5-3.7x
    // against a window its process never had, compacting at a third of its row's window forever.
    // A running session is reached through the window it reports on its status line instead.
    @Test
    fun `launch spec carries the pinned row's window as a Long`(@TempDir tmp: Path) {
        val window = Int.MAX_VALUE.toLong() + 1
        val model = ModelEntry(id = "m", contextWindow = window)
        val base = build(tmp, Dialect.ANTHROPIC_PASSTHROUGH)
        val ctx = base.copy(
            providerCfg = base.providerCfg.copy(models = listOf(model)),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-splice--",
                models = listOf(model),
                defaultContextWindow = window,
                pinnedModel = model.id,
            ),
        )

        val spec = factory(tmp).launchSpecFor(ctx, 3099, forwardClientAuth = true)

        assertEquals(
            ctx.catalog.clientLaunchWindow,
            spec.models.contextWindow,
            "the launch env is the catalog's number",
        )
        assertEquals(window, spec.models.contextWindow, "the pinned row's own window, as a Long")
    }

    @Test
    fun `launch spec exposes labels only for the head catalog`(@TempDir tmp: Path) {
        val shown = ModelEntry(id = "shown", label = "Shown", contextWindow = 500_000)
        val hidden = ModelEntry(id = "hidden", label = "Hidden", contextWindow = 256_000)
        val base = build(tmp, Dialect.OPENAI_CHAT)
        val head = base.listener.copy(
            pinnedModel = shown.id,
            models = listOf(HeadModel(shown.id, slot = "opus")),
            claude = base.head.claude.copy(configDir = "$tmp/.claude-labels"),
        )
        val provider = base.providerCfg.copy(
            auth = AuthConfig(kind = "api-key", env = "FIXTURE_KEY"),
            models = listOf(hidden, shown),
        )
        val inputs = HeadBuildInputs(ConfigService(StatePaths(baseOverride = tmp)), SignInPlanner())
        val ctx = inputs.providerContext(base.key, head, provider, legacyKnobsGovern = false)
        val spec = factory(tmp).launchSpecFor(ctx, 3099, forwardClientAuth = false)
        val launch = LaunchService(ClaudeConfigMaterializer(tmp.resolve("home")))
            .launchOutcome(spec, emptyList(), dangerouslySkipPermissions = false) as LaunchOutcome.Ready

        assertEquals(shown.id, launch.recipe.env["ANTHROPIC_DEFAULT_OPUS_MODEL"])
        assertEquals(shown.label, launch.recipe.env["ANTHROPIC_DEFAULT_OPUS_MODEL_NAME"])

        assertEquals(listOf(shown.id), spec.models.availableModelIds)
        assertEquals(mapOf(shown.id to shown.label), spec.models.modelLabels)
        assertEquals(mapOf("opus" to shown.id), spec.models.tiers.byTier)
        assertEquals(
            listOf(shown.id),
            spec.models.modelOptionsCache.jsonArray.map { it.jsonObject.getValue("value").jsonPrimitive.content },
        )
    }

    // V4-115: cross-head `-r SESSION_ID` resolves across the OTHER heads' config dirs — and nobody
    // else's. The list comes from the TOPOLOGY, never from a listing of $HOME: a directory that
    // merely exists on this machine is not a head this daemon serves, and reading someone's
    // transcripts from it would be exactly the leak V4-115 removes. The omitted-config_dir arm also
    // pins the per-head default: `~/.claude-<key>`, never the vanilla ~/.claude.
    @Test
    fun `sibling config dirs are the other topology heads, each under its own per-head default`(@TempDir tmp: Path) {
        val topology = Topology(
            heads = mapOf(
                "claude-kimi" to HeadConfig(
                    provider = "anthropic",
                    port = 3101,
                    discoveryPrefix = "claude-kimi--",
                    pinnedModel = "k3-256k",
                    claude = ClaudeWrapperConfig(command = "claude-kimi", configDir = "$tmp/kimi"),
                ),
                "claude-grok" to HeadConfig(
                    provider = "anthropic",
                    port = 3102,
                    discoveryPrefix = "claude-grok--",
                    pinnedModel = "grok-4",
                    claude = ClaudeWrapperConfig(command = "claude-grok"),
                ),
            ),
        )

        val spec = factory(tmp, topology).launchSpecFor(build(tmp, Dialect.ANTHROPIC_PASSTHROUGH), 3099, false)

        assertEquals(
            listOf(
                tmp.resolve("kimi").toString(),
                Paths.get(System.getProperty("user.home"), ".claude-claude-grok").toString(),
            ).sorted(),
            spec.trees.siblings.map { it.toString() }.sorted(),
        )
        assertFalse(spec.trees.siblings.contains(spec.trees.own), "a head never adopts from itself")
        assertFalse(
            spec.trees.siblings.any { it.fileName.toString() == ".claude" },
            "the vanilla ~/.claude tree is never a resume source",
        )
    }

    // V4-119: /statusline/{head} is guarded, and the command this factory writes into every head's
    // settings used to carry no Authorization header — so every launched head's status line 401d
    // while the suite stayed green. v0.4.0: it then carried the MANAGEMENT key inline, which sat in
    // settings.json and in curl's argv (/proc/<pid>/cmdline, readable by every local user). The
    // command now names a 0600 header file holding the TURN key and carries no key of either kind;
    // the pin ties that file's bearer to the turn key the heads check.
    @Test
    fun `the statusline command names the turn-key header file and carries no key itself`(@TempDir tmp: Path) {
        val mgmt = MgmtKey(StatePaths(baseOverride = tmp))
        val turn = TurnKey(mgmt).get()
        val spec = factory(tmp, mgmtKey = mgmt).launchSpecFor(
            build(tmp, Dialect.ANTHROPIC_PASSTHROUGH),
            controlPort = 3099,
            forwardClientAuth = false,
        )
        assertFalse(spec.gateway.statuslineCommand.contains(mgmt.get()), "no management key in settings.json or argv")
        assertFalse(spec.gateway.statuslineCommand.contains(turn), "no turn key inline either")
        val header = Regex("-H '@([^']+)'").find(spec.gateway.statuslineCommand)?.groupValues?.get(1)
        assertTrue(header != null, "the bearer rides a header file: ${spec.gateway.statuslineCommand}")
        assertEquals("Authorization: Bearer $turn\n", Files.readString(Path.of(header!!)))
    }

    // v0.4.0: a session's credential is the turn key, never the management key that opens the whole control
    // plane. Oct 26 (key rotation): ANTHROPIC_AUTH_TOKEN is read once, so a session holding it was stranded by a
    // rotated key. The session gets a key helper instead, a command Claude Code runs through its shell and runs
    // again after a 401. It reads the 0600 header file, so it prints the turn key current at that moment and
    // carries no key in settings.json itself.
    @Test
    fun `the key helper prints the current turn key, and the new one after a rotation`(@TempDir tmp: Path) {
        val mgmt = MgmtKey(StatePaths(baseOverride = tmp))
        val turn = TurnKey(mgmt)
        val spec = factory(tmp, mgmtKey = mgmt).launchSpecFor(
            build(tmp, Dialect.ANTHROPIC_PASSTHROUGH),
            controlPort = 3099,
            forwardClientAuth = false,
        )
        val helper = (spec.gateway.bearer as? GatewayBearer.Helper)?.command
        assertTrue(helper != null, "a gateway head's session reads its key through a helper: ${spec.gateway.bearer}")
        assertFalse(helper!!.contains(turn.get()) || helper.contains(mgmt.get()), "the helper carries no key itself")
        assertEquals(turn.get(), shellOutput(helper))
        val before = turn.get()
        mgmt.replace()
        turn.headerFile() // the rotation rewrites the file the helper reads
        assertNotEquals(before, turn.get())
        assertEquals(turn.get(), shellOutput(helper), "the next run of the helper hands the session the new key")
    }

    /** What Claude Code reads from its key helper: the command's output through a shell, trimmed. */
    private fun shellOutput(command: String): String {
        val process = ProcessBuilder("sh", "-c", command).start()
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        check(process.waitFor(10, TimeUnit.SECONDS)) { "key helper did not exit within 10s: $command" }
        return out
    }

    // The pin that matters: drive the MATERIALIZED command against a real ControlServer statusline
    // route and assert the guard passes (200), not 401. The route is registered unconditionally
    // (ControlServer.kt:158) and `guarded` runs BEFORE any head resolution, so an empty heads map
    // still exercises the guard: the bearer clears it to a 200, its absence is a 401 — the exact
    // observable the defect was about. The command is driven as production drives it, via bash.
    @Test
    fun `the materialized statusline command clears the guarded route with a 200`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp)
        val server = controlServerFor(
            port = 0,
            // bound by the OS at start and read back below: no lease-then-bind window
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = MgmtKey(paths), log = {}),
        )
        runBlocking { server.start() }
        val port = server.listeningPort
        try {
            awaitListening(port)
            val spec = factory(tmp).launchSpecFor(
                build(tmp, Dialect.ANTHROPIC_PASSTHROUGH),
                controlPort = port,
                forwardClientAuth = false,
            )
            assertEquals(
                200,
                statuslineStatus(spec.gateway.statuslineCommand),
                "materialized command: ${spec.gateway.statuslineCommand}",
            )
        } finally {
            server.stop()
        }
    }

    /** The statusline command is a shell one-liner (`curl -sS … --data-binary @- …`) with no status
     *  code of its own: `-sS` prints the body and exits 0 on a 401 too. Append curl's
     *  `--write-out '%{http_code}'` (body redirected to /dev/null) so the SAME invocation — same
     *  URL, method, bearer, stdin source — reports the code we assert on. `{}` is the minimal
     *  statusline payload; the route answers before reading it when the head is unknown. */
    private fun statuslineStatus(command: String): Int {
        val driven = "$command --output /dev/null --write-out '%{http_code}'"
        val process = ProcessBuilder("bash", "-c", driven).start()
        process.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        check(process.waitFor(10, TimeUnit.SECONDS)) { "statusline command did not exit within 10s: $driven" }
        return out.toInt()
    }

    // Poll the CONDITION (a listening socket) with a deadline, never a sleep-for-a-duration:
    // Netty binds asynchronously after ControlServer.start(), and a fixed wait is the flaky guess
    // kt-tests-no-wall-clock forbids. LockSupport.parkNanos is the backoff, not Thread.sleep.
    private fun awaitListening(port: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (runCatching { Socket("127.0.0.1", port).use { } }.isFailure) {
            check(System.currentTimeMillis() < deadline) { "nothing listening on :$port" }
            LockSupport.parkNanos(5_000_000L)
        }
    }
}
