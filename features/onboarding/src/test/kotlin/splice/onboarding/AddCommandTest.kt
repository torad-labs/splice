// `splice add` (v0.4.0, FEATURES.md §1) against a fake HOME, no network, no terminal: a second
// provider lands after the empty starter without editing TOML; every refusal and every failed check
// leaves the previous file byte-identical. Nov 30, 2026 (0.7.0): heads are not supported, so these tests read what the
// add writes and says as a person sees it: one `[providers.<key>]` block, no head, port or launcher, and a live turn
// through the gateway on the model `/model` names. The head, port and command-link assertions were rewritten here.
package splice.onboarding

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKindRegistry
import splice.core.util.EnvReader
import splice.core.util.TopologyRefusal
import splice.daemonclient.BoundDaemon
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private const val HOUR_MS = 3_600_000L
private const val TOKENS = """{"tokens":{"access_token":"a","refresh_token":"r"}}"""
private const val EDIT = "\n# edited meanwhile\n"
private val ANSI = Regex("\u001B\\[[0-9;]*m")

class AddCommandTest {
    private val env = EnvReader { name -> if (name in KEYED) "k" else null }

    /** The providers a sign-in ran for. */
    private val logins = mutableListOf<String>()

    /** Every line the add printed, colours removed. */
    private val said = mutableListOf<String>()

    /** What each live turn was sent on: the provider key and the model. */
    private val liveSent = mutableListOf<Pair<String, String>>()
    private var restarted = 0

    /** How many times the checkup ran. */
    private var doctored = 0

    /** Whether the asked-for restart succeeds; one test turns it off. */
    private var restartOk = true

    /** What happens to splice.toml while the sign-in runs, the race the verb must refuse to overwrite. */
    private enum class DuringLogin { NOTHING, EDIT, DELETE }

    private fun http(routes: Map<String, String>) = AddHttp { method, url, _, _ ->
        routes["$method $url"]?.let { AddHttpReply(200, it) }
    }

    private fun command(
        http: AddHttp,
        login: Boolean = true,
        daemonUp: Boolean = false,
        status: AddDaemonStatus = AddDaemonStatus { if (daemonUp) BoundDaemon.Up else BoundDaemon.Free },
        during: DuringLogin = DuringLogin.NOTHING,
        answers: Map<String, ArrayDeque<String>> = emptyMap(),
    ) = AddCommand(
        output = TerminalOutput { line -> said += line.replace(ANSI, "") },
        errors = TerminalOutput(System.err::println),
        checks = AddChecks(TerminalOutput(::println), http),
        ports = AddPorts(
            login = { key, provider, _ ->
                if (login) {
                    Files.writeString(authFile(provider.auth.kind), TOKENS)
                    logins += key
                }
                when (during) {
                    DuringLogin.NOTHING -> Unit
                    DuringLogin.EDIT -> Files.writeString(config(), Files.readString(config()) + EDIT)
                    DuringLogin.DELETE -> Files.delete(config())
                }
                login
            },
            restart = {
                restarted += 1
                restartOk
            },
            daemonStatus = status,
            prompt = { question, default -> answers[question]?.removeFirstOrNull()?.ifEmpty { default } ?: default },
            liveTurn = { provider, model, _ ->
                liveSent += provider to model
                AddLiveResult(true, "the gateway answered a turn on $model")
            },
            doctor = {
                doctored += 1
                true
            },
        ),
    )

    private fun authFile(kind: String): Path {
        val file = Path.of(TopologyLoader.expandHome(checkNotNull(AuthKindRegistry.defaultAuthFileFor(kind))))
        Files.createDirectories(file.parent)
        return file
    }

    private fun config(): Path = TopologyLoader.configPath(env)

    private fun starter(): String {
        TopologyLoader.loadOrMaterialize(config())
        return Files.readString(config())
    }

    private fun configuredOpenRouter(): String {
        val before = starter()
        val profile = requireNotNull(AddProfiles().find("openrouter"))
        val configured = before + AddProfiles().toml(profile, "openrouter")
        Files.writeString(config(), configured)
        return configured
    }

    private val fwRoutes = mapOf(
        "GET http://localhost:1/v1" to "{}",
        "GET http://localhost:1/v1/models" to """{"data":[{"id":"m"},{"id":"other"}]}""",
    )

    @Test
    fun `setup saves a profile without probing or restarting the daemon`(@TempDir home: Path) =
        UserHome.within(home) {
            Files.createDirectories(config().parent)
            Files.writeString(config(), "")
            val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--model", "m:1000")
            val setup = command(http(fwRoutes), status = { error("setup owns activation") })
            val saved = runBlocking { setup.saveProfile(args + "--yes", env) }
            assertEquals("fw", saved?.key)
            assertEquals(setOf("fw"), TopologyLoader.parse(Files.readString(config())).providers.keys)
            assertEquals(0, restarted)
            assertEquals(0, doctored)
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an add on an empty file writes only its provider and checks it through the gateway`(@TempDir home: Path) =
        UserHome.within(home) {
            Files.createDirectories(config().parent)
            Files.writeString(config(), "")
            val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--model", "m:1000")
            val ok = runBlocking { command(http(fwRoutes)).add(args + listOf("--live", "--yes"), env) }
            assertTrue(ok, said.joinToString("\n"))
            val text = Files.readString(config())
            val topology = TopologyLoader.parse(text)
            assertEquals(setOf("fw"), topology.providers.keys)
            assertTrue(topology.heads.isEmpty(), text)
            assertFalse("[heads." in text || "port =" in text || "command =" in text, text)
            assertEquals("FW_API_KEY", topology.providers.getValue("fw").auth.env)
            assertEquals(1000L, topology.providers.getValue("fw").models.single().contextWindow)
            assertEquals(listOf("fw" to "claude-fw--m"), liveSent, "one turn, on the model /model names")
            val shown = said.joinToString("\n")
            assertTrue("(+[providers.fw])" in shown, shown)
            assertTrue("splice launch claude, then /model claude-fw--m" in shown, shown)
            assertFalse(Regex("(?i)\\bhead\\b|\\bport\\b").containsMatchIn(shown), shown)
            assertFalse(Regex("claude-fw(?!--)").containsMatchIn(shown), "a launcher is named: $shown")
            assertEquals(0, restarted, "no daemon was up, nothing to restart")
            assertEquals(1, doctored, "a saved provider ends with the checkup run, not a hint to run it")
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an add after the starter appends to it`(@TempDir home: Path) = UserHome.within(home) {
        val before = starter()
        val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--model", "m:1000")
        assertTrue(runBlocking { command(http(fwRoutes)).add(args + "--yes", env) })
        val text = Files.readString(config())
        assertTrue(text.startsWith(before.trimEnd('\n')), "the previous file is a prefix of the new one")
        assertEquals(setOf("fw"), TopologyLoader.parse(text).providers.keys)
    }

    @Test
    fun `a config that does not parse is left byte-identical and nothing is asked or installed`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        Files.createDirectories(config().parent)
        Files.writeString(config(), "not = [toml")
        val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1") +
            listOf("--model", "m:1000", "--yes")

        val refused = assertThrows<TopologyRefusal> { runBlocking { command(http(fwRoutes)).add(args, env) } }

        assertTrue(refused.findings.any { it.line == 1 }, refused.findings.toString())
        assertEquals("not = [toml", Files.readString(config()))
        assertTrue(logins.isEmpty())
        assertEquals(0, restarted)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the live check turn is not sent unless asked for`(@TempDir home: Path) = UserHome.within(home) {
        starter()
        val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1") +
            listOf("--model", "m:1000", "--yes")

        val ok = runBlocking { command(http(fwRoutes)).add(args, env) }

        assertTrue(ok)
        assertTrue(liveSent.isEmpty(), "yes to the questions is not yes to the live turn")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an unreachable endpoint or an unlisted model writes nothing`(@TempDir home: Path) = UserHome.within(home) {
        val before = starter()
        val base = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--yes")
        val unreachable = runBlocking { command(http(emptyMap())).add(base + listOf("--model", "m:1000"), env) }
        assertFalse(unreachable)
        val unlisted = runBlocking { command(http(fwRoutes)).add(base + listOf("--model", "nope:1000"), env) }
        assertFalse(unlisted)
        assertEquals(before, Files.readString(config()))
        assertEquals(0, doctored, "an add that wrote nothing runs no checkup")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a taken key, a missing base url and an unknown profile are refused before anything is asked`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = configuredOpenRouter()
        val cmd = command(http(fwRoutes))
        val taken = listOf("api-key", "--name", "openrouter", "--base-url", "http://x", "--model", "m")
        assertFalse(runBlocking { cmd.add(taken, env) })
        assertFalse(runBlocking { cmd.add(listOf("api-key", "--name", "fw", "--model", "m"), env) })
        assertFalse(runBlocking { cmd.add(listOf("api-key", "--base-url", "http://x", "--model", "m"), env) })
        assertFalse(runBlocking { cmd.add(listOf("nope"), env) })
        assertEquals(before, Files.readString(config()))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a mistyped flag, a flag without its value or a second word is refused, not swallowed`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val cmd = command(http(fwRoutes))
        val good = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--model", "m", "--yes")
        listOf(
            good + "--nam" + "x",
            good + "--modle" + "m",
            good + "extra",
            good + "--model",
            good + "--model" + "--live",
            listOf("-y", "api-key"),
        ).forEach { args -> assertFalse(runBlocking { cmd.add(args, env) }, args.toString()) }
        assertEquals(before, Files.readString(config()), "nothing written for a refused command line")
    }

    @Test
    fun `a config edited while the sign-in ran is not overwritten, and a failed restart is not a success`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val routes = mapOf("GET https://chatgpt.com/backend-api/codex" to "{}")
        val racing = command(http(routes), daemonUp = true, during = DuringLogin.EDIT)
        assertFalse(runBlocking { racing.add(listOf("codex", "--yes"), env) }, "the write is refused")
        assertEquals(before + EDIT, Files.readString(config()), "the edit survives, not the add")
        Files.writeString(config(), before)
        restartOk = false
        val failing = command(http(routes), daemonUp = true)
        assertFalse(runBlocking { failing.add(listOf("codex", "--yes"), env) }, "asked-for restart failed")
        assertTrue(Files.readString(config()).contains("[providers.codex]"), "but it is saved for splice restart")
        val then = "'codex' is saved; run splice restart, then splice launch claude"
        assertTrue(said.any { then in it }, said.toString())
    }

    @Test
    fun `a config deleted while the sign-in ran is refused, not recreated from the stale candidate`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        starter()
        val routes = mapOf("GET https://chatgpt.com/backend-api/codex" to "{}")
        val racing = command(http(routes), daemonUp = true, during = DuringLogin.DELETE)
        val out = capture { assertFalse(runBlocking { racing.add(listOf("codex", "--yes"), env) }) }
        assertTrue(out.contains("could not be read again"), out)
        assertFalse(Files.exists(config()), "a rename must not recreate the file from the stale candidate")
        assertEquals(0, restarted)
    }

    @Test
    fun `a typed context window takes 32k or commas, asks again on non-integers, refuses after three misses`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--yes")
        val shorthand = command(
            http(fwRoutes),
            answers = mapOf(
                "model id (blank when done):" to ArrayDeque(listOf("m", "")),
                "context window for m:" to ArrayDeque(listOf("32k")),
            ),
        )
        assertTrue(runBlocking { shorthand.add(args, env) })
        val firstSaved = TopologyLoader.parse(Files.readString(config())).providers.getValue("fw").models.single()
        assertEquals(32_000L, firstSaved.contextWindow, "32k shorthand accepted directly")

        Files.writeString(config(), before)
        val retried = command(
            http(fwRoutes),
            answers = mapOf(
                "model id (blank when done):" to ArrayDeque(listOf("m", "")),
                "context window for m:" to ArrayDeque(listOf("abc", "99999999999999999999", "64,000")),
            ),
        )
        assertTrue(runBlocking { retried.add(args, env) })
        val window = TopologyLoader.parse(Files.readString(config())).providers.getValue("fw").models.single()
        assertEquals(64_000L, window.contextWindow, "the third answer, never the 128000 default")
        Files.writeString(config(), before)
        val refused = command(
            http(fwRoutes),
            answers = mapOf(
                "model id (blank when done):" to ArrayDeque(listOf("m", "")),
                "context window for m:" to ArrayDeque(listOf("abc", "1.5", "-3", "64000")),
            ),
        )
        val out = capture { assertFalse(runBlocking { refused.add(args, env) }) }
        assertTrue(out.contains("must be a positive integer"), out)
        assertTrue(
            out.contains("splice add: context window for m must be a positive integer (tokens)"),
            out,
        )
        assertTrue(!out.contains("withheld"), out)
        assertEquals(before, Files.readString(config()), "nothing written")
    }

    @Test
    fun `omitting model window adopts the smaller window served by the endpoint instead of failing against 128000`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        starter()
        val routes = fwRoutes + (
            "GET http://localhost:1/v1/models" to """{"data":[{"id":"qwen3:4b","context_length":32768}]}"""
            )
        val address = listOf("--base-url", "http://localhost:1/v1")
        val args = listOf("api-key", "--name", "fw") + address + listOf("--model", "qwen3:4b", "--yes")
        assertTrue(runBlocking { command(http(routes)).add(args, env) }, said.joinToString("\n"))
        val saved = TopologyLoader.parse(Files.readString(config())).providers.getValue("fw").models.single()
        assertEquals("qwen3:4b" to 32_768L, saved.id to saved.contextWindow)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a model id may carry colons and the window is the last segment, a non-positive window is refused`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val routes = fwRoutes + ("GET http://localhost:1/v1/models" to """{"data":[{"id":"qwen3:4b"},{"id":"m"}]}""")
        val base = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--yes")
        assertFalse(runBlocking { command(http(routes)).add(base + "--model" + "m:0", env) })
        assertFalse(runBlocking { command(http(routes)).add(base + "--model" + "m:-1", env) })
        assertEquals(before, Files.readString(config()), "nothing written for a non-positive window")
        val twice = base + "--model" + "qwen3:4b:32768" + "--model" + "qwen3:4b"
        assertFalse(runBlocking { command(http(routes)).add(twice, env) }, "one id, two windows: refused")
        assertEquals(before, Files.readString(config()), "nothing written for a repeated model id")
        val two = base + "--model" + "qwen3:4b:32768" + "--model" + "m"
        assertTrue(runBlocking { command(http(routes)).add(two, env) })
        val models = TopologyLoader.parse(Files.readString(config())).providers.getValue("fw").models
        assertEquals(listOf("qwen3:4b" to 32_768L, "m" to 128_000L), models.map { it.id to it.contextWindow })
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a config without a trailing newline, or empty, is still added to`(@TempDir home: Path) =
        UserHome.within(home) {
            val trimmed = starter().trimEnd('\n')
            Files.writeString(config(), trimmed)
            val base = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1", "--model", "m", "--yes")
            assertTrue(runBlocking { command(http(fwRoutes)).add(base, env) }, "one newline is not a change")
            assertTrue(Files.readString(config()).startsWith(trimmed + "\n"), "the file is appended, not rewritten")
            Files.writeString(config(), "")
            assertTrue(runBlocking { command(http(fwRoutes)).add(base, env) }, "an empty file")
            assertTrue(Files.readString(config()).contains("[providers.fw]"))
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a server with no model list lets the add go on with the models the person typed`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        starter()
        val noList = fwRoutes.filterKeys { !it.endsWith("/models") }
        val args = listOf("api-key", "--name", "fw", "--base-url", "http://localhost:1/v1") +
            listOf("--model", "m:1000", "--yes")
        assertTrue(runBlocking { command(http(noList)).add(args, env) })
        val saved = TopologyLoader.parse(Files.readString(config())).providers.getValue("fw").models.single()
        assertEquals("m", saved.id, "the typed model was saved")
    }

    @Test
    fun `an oauth file without token material still requires a sign-in`(@TempDir home: Path) = UserHome.within(home) {
        val before = starter()
        Files.writeString(authFile("chatgpt-oauth"), "{}")
        val routes = mapOf("GET https://chatgpt.com/backend-api/codex" to "{}")
        assertFalse(runBlocking { command(http(routes), login = false).add(listOf("codex", "--yes"), env) })
        assertEquals(before, Files.readString(config()))
        assertTrue(runBlocking { command(http(routes)).add(listOf("codex", "--yes"), env) })
        assertEquals(listOf("codex"), logins, "the gutted file did not stand in for a sign-in")
    }

    @Test
    fun `a kimi file with only an access token requires a sign-in, one with a refresh token is accepted`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val routes = mapOf("GET https://api.kimi.com/coding" to "{}")
        Files.writeString(authFile("kimi-oauth"), """{"access_token":"dead"}""")
        assertFalse(runBlocking { command(http(routes), login = false).add(listOf("kimi", "--yes"), env) })
        assertEquals(before, Files.readString(config()))
        Files.writeString(authFile("kimi-oauth"), """{"access_token":"a","refresh_token":"r","expires_at":1}""")
        assertTrue(runBlocking { command(http(routes), login = false).add(listOf("kimi", "--yes"), env) })
        val topology = TopologyLoader.parse(Files.readString(config()))
        assertEquals("kimi-oauth", topology.providers.getValue("kimi").auth.kind)
        assertTrue(logins.isEmpty(), "no sign-in ran: the flat kimi file is refreshable")
    }

    @Test
    fun `a muse file with an account token is accepted even without a minted key`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val routes = mapOf("GET https://api.meta.ai/v1" to "{}")
        Files.writeString(authFile("muse-oauth"), "{}")
        assertFalse(runBlocking { command(http(routes), login = false).add(listOf("muse", "--yes"), env) })
        assertEquals(before, Files.readString(config()))
        Files.writeString(authFile("muse-oauth"), """{"access_token":"acct-token-fake"}""")
        assertTrue(runBlocking { command(http(routes), login = false).add(listOf("muse", "--yes"), env) })
        val topology = TopologyLoader.parse(Files.readString(config()))
        assertEquals("muse-oauth", topology.providers.getValue("muse").auth.kind)
        assertTrue(logins.isEmpty(), "no sign-in ran: the account token is enough")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a chatgpt file with token fields under a decoy object and an empty tokens object requires a sign-in`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        val before = starter()
        val decoy = """{"metadata":{"access_token":"a","refresh_token":"r"},"tokens":{}}"""
        Files.writeString(authFile("chatgpt-oauth"), decoy)
        val routes = mapOf("GET https://chatgpt.com/backend-api/codex" to "{}")
        assertFalse(runBlocking { command(http(routes), login = false).add(listOf("codex", "--yes"), env) })
        assertEquals(before, Files.readString(config()))
    }

    @Test
    fun `a grok file with an expired token and no refresh requires a sign-in, a future expiry is accepted`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        starter()
        val routes = mapOf("GET https://api.x.ai/v1" to "{}")
        Files.writeString(authFile("grok-oauth"), """{"tokens":{"access_token":"a"},"expires":1}""")
        assertFalse(runBlocking { command(http(routes), login = false).add(listOf("grok", "--yes"), env) })
        val ahead = System.currentTimeMillis() + HOUR_MS
        Files.writeString(authFile("grok-oauth"), """{"tokens":{"access_token":"a"},"expires":$ahead}""")
        assertTrue(runBlocking { command(http(routes), login = false).add(listOf("grok", "--yes"), env) })
        assertTrue(logins.isEmpty())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the claude profile lands with no credential of its own`(@TempDir home: Path) = UserHome.within(home) {
        starter()
        val routes = mapOf("GET https://api.anthropic.com" to "{}")
        assertTrue(runBlocking { command(http(routes), login = false).add(listOf("claude", "--yes"), env) })
        val topology = TopologyLoader.parse(Files.readString(config()))
        assertEquals("client", topology.providers.getValue("claude").auth.kind)
        assertTrue(logins.isEmpty(), "no sign-in of its own")
        assertTrue(said.any { "uses your Claude Code sign-in in ~/.claude read-only" in it }, said.toString())
        assertTrue(said.any { "accounts added on splice's accounts page" in it }, said.toString())
        assertFalse(said.any { "Claude's models are in /model" in it }, said.toString())
    }

    /** What the add printed while [block] ran. */
    private fun capture(block: () -> Unit): String {
        val from = said.size
        block()
        return said.drop(from).joinToString("\n")
    }
}

/** Kept separate from the configuration-refusal tests: a check runs only after the add is committed. */
class AddLiveCommandTest {
    @ParameterizedTest
    @ValueSource(strings = ["codex", "grok", "kimi", "muse", "claude"])
    fun `yes to the live check keeps every subscription and client-auth provider`(name: String, @TempDir home: Path) {
        checkSaved(name, home, explicit = false, throws = false)
    }

    @Test
    fun `--live also keeps the provider when the check throws`(@TempDir home: Path) {
        checkSaved("codex", home, explicit = true, throws = true)
    }

    private fun checkSaved(name: String, home: Path, explicit: Boolean, throws: Boolean) = UserHome.within(home) {
        val env = EnvReader { null }
        val config = TopologyLoader.configPath(env)
        TopologyLoader.loadOrMaterialize(config)
        val profile = requireNotNull(AddProfiles().find(name))
        if (name != "claude") seedCredential(profile.provider.authKind)
        val output = mutableListOf<String>()
        val events = mutableListOf<String>()
        val discoveredId = "live-$name-model"
        val http = AddHttp { _, url, _, _ ->
            AddHttpReply(200, if (url.contains("/models")) """{"data":[{"id":"$discoveredId"}]}""" else "{}")
        }
        val ports = AddPorts(
            login = { _, _, _ -> error("the synthetic credential is already present") },
            restart = { events.add("restarted") },
            daemonStatus = { BoundDaemon.Up },
            prompt = { question, default -> if (question.startsWith("Run one short live")) "yes" else default },
            liveTurn = { provider, model, _ ->
                assertTrue(provider in TopologyLoader.parse(Files.readString(config)).providers)
                assertEquals(listOf("restarted"), events)
                assertEquals(profile.head.key, provider)
                if (name == "claude") {
                    assertEquals("claude", model, "client-auth Claude uses its own model without hardcoded ids")
                } else {
                    assertEquals("claude-$provider--$discoveredId", model, "live turn uses the API-discovered model")
                }
                events += "checked"
                if (throws) throw java.io.IOException("synthetic failure")
                AddLiveResult(false, "the gateway answered HTTP 503 for $model")
            },
        )
        val args = listOf(name) + if (explicit) listOf("--live", "--yes") else emptyList()
        val terminal = TerminalOutput(output::add)
        val command = AddCommand(terminal, terminal, AddChecks(terminal, http), ports)
        val ok = runBlocking { command.add(args, env) }
        assertTrue(ok, output.toString())
        val saved = TopologyLoader.parse(Files.readString(config))
        assertTrue(profile.head.key in saved.providers && saved.heads.isEmpty(), name)
        assertEquals(listOf("restarted", "checked"), events)
        assertTrue(output.any { it.contains("'${profile.head.key}' is saved") }, output.toString())
        assertFalse(output.any { it.contains("nothing written") }, output.toString())
    }

    private fun seedCredential(kind: String) {
        val path = Path.of(TopologyLoader.expandHome(checkNotNull(AuthKindRegistry.defaultAuthFileFor(kind))))
        Files.createDirectories(path.parent)
        val text = when (kind) {
            "grok-oauth" -> """{"tokens":{"access_token":"a"},"expires":${Long.MAX_VALUE}}"""
            "kimi-oauth" -> """{"access_token":"a","refresh_token":"r","expires_at":1}"""
            "muse-oauth" -> """{"access_token":"acct-token-fake"}"""
            else -> TOKENS
        }
        Files.writeString(path, text)
    }
}

/** The API-key variables the fake environment holds. */
private val KEYED = setOf("FW_API_KEY", "OPENROUTER_API_KEY")
