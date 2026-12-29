package splice.app.cli.launch

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.cli.Command
import splice.app.cli.CommandParser
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.client.resume.AuthHeaderFile
import splice.client.resume.ResumeHookTarget
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.AuthKind
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.head.GatewayTurn
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path

class SideBySideCliLaunchTest {
    @Test
    fun `CommandParser parses splice launch claude and claude-desktop`() {
        val parser = CommandParser()
        val claudeArgs = arrayOf("launch", "claude", "-p", "hi")
        assertEquals(Command.Launch(listOf("claude", "-p", "hi")), parser.parse(claudeArgs))
        assertEquals(Command.Launch(listOf("claude-desktop")), parser.parse(arrayOf("launch", "claude-desktop")))
        assertTrue(parser.help(arrayOf("launch", "--help"))?.contains("claude-desktop") == true)
        assertTrue(parser.help(arrayOf("launch", "claude", "--help"))?.contains("--fail-if-exhausted") == true)
        assertEquals(null, parser.help(arrayOf("launch", "claude", "--", "--help")))
    }

    @Test
    fun `launchSideBySide attaches login, speed and session-start hooks in overlay without touching claude dir`(
        @TempDir home: Path,
    ) = runBlocking {
        UserHome.within(home) {
            val (statePaths, terminal) = openTerminal(listOf(fakeChatGptProvider()), withHookTarget = true)
            val spec = requireNotNull(terminal.launchSideBySide())
            assertNotNull(spec)
            assertEquals("http://127.0.0.1:3096/door", spec.env["ANTHROPIC_BASE_URL"])
            assertFalse("DISABLE_LOGIN_COMMAND" in spec.env)
            assertTrue("DISABLE_LOGIN_COMMAND" in spec.unset && "DISABLE_LOGOUT_COMMAND" in spec.unset)
            assertFalse(Files.exists(home.resolve(".claude/commands/login.md")))
            assertFalse(Files.exists(home.resolve(".claude")))

            val overlay = Json.parseToJsonElement(spec.overlay).jsonObject
            val overlayEnv = overlay["env"]!!.jsonObject
            assertEquals("0", overlayEnv["DISABLE_LOGIN_COMMAND"]?.jsonPrimitive?.content)
            assertEquals("0", overlayEnv["DISABLE_LOGOUT_COMMAND"]?.jsonPrimitive?.content)
            val hooks = overlay["hooks"]!!.jsonObject
            val ups = hooks["UserPromptSubmit"]!!.jsonArray.toString()
            val start = hooks["SessionStart"]!!.jsonArray.toString()
            assertTrue("splice-login-hook.sh" in ups, "overlay must carry /login hook: $ups")
            assertTrue("splice-speed-hook.sh" in ups, "overlay must carry /fast hook when ChatGPT is active: $ups")
            assertTrue("splice-door-start-hook.sh" in start, "overlay must carry SessionStart hook: $start")
            assertTrue("/hooks/speed/door" in Files.readString(statePaths.doorLoginDir.resolve("splice-speed-hook.sh")))
            val startScript = Files.readString(statePaths.doorLoginDir.resolve("splice-door-start-hook.sh"))
            assertTrue("/hooks/resume/door" in startScript, startScript)
        }
    }

    @Test
    fun `launchSideBySide omits speed hook when no ChatGPT provider is in the lineup`(
        @TempDir home: Path,
    ) = runBlocking {
        UserHome.within(home) {
            val (_, terminal) = openTerminal(emptyList(), withHookTarget = true)
            val spec = requireNotNull(terminal.launchSideBySide())
            val hooks = Json.parseToJsonElement(spec.overlay).jsonObject["hooks"]!!.jsonObject
            val ups = hooks["UserPromptSubmit"]!!.jsonArray.toString()
            assertTrue("splice-login-hook.sh" in ups, ups)
            assertFalse("splice-speed-hook.sh" in ups, "no ChatGPT provider -> no speed hook: $ups")
            assertTrue("splice-door-start-hook.sh" in hooks["SessionStart"]!!.jsonArray.toString())
        }
    }

    @Test
    fun `launchSideBySide disables built-in login when splice login command is already laid`(
        @TempDir home: Path,
    ) = runBlocking {
        UserHome.within(home) {
            val commands = Files.createDirectories(home.resolve(".claude/commands"))
            Files.writeString(commands.resolve("login.md"), "SPLICE_CODEX_LOGIN \$ARGUMENTS\n")
            val (_, terminal) = openTerminal(listOf(fakeChatGptProvider()), withHookTarget = false)
            val spec = requireNotNull(terminal.launchSideBySide())
            assertEquals("1", spec.env["DISABLE_LOGIN_COMMAND"])
            assertFalse("DISABLE_LOGIN_COMMAND" in spec.unset)
            val overlayEnv = Json.parseToJsonElement(spec.overlay).jsonObject["env"]!!.jsonObject
            assertEquals("1", overlayEnv["DISABLE_LOGIN_COMMAND"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `a login command the disk refuses leaves the built-in login on`(@TempDir home: Path) = runBlocking {
        UserHome.within(home) {
            Files.writeString(Files.createDirectories(home.resolve(".claude")).resolve("commands"), "not a folder")
            val (_, terminal) = openTerminal(emptyList(), withHookTarget = false)

            val spec = requireNotNull(terminal.launch())

            assertFalse("DISABLE_LOGIN_COMMAND" in spec.env, "no /login is left to sign in with")
        }
    }

    @Test
    fun `a person's own login command keeps answering instead of the built-in one`(@TempDir home: Path) = runBlocking {
        UserHome.within(home) {
            val commands = Files.createDirectories(home.resolve(".claude/commands"))
            Files.writeString(commands.resolve("login.md"), "my own login\n")
            val (_, terminal) = openTerminal(emptyList(), withHookTarget = false)

            assertEquals("1", requireNotNull(terminal.launch()).env["DISABLE_LOGIN_COMMAND"])
        }
    }

    private suspend fun openTerminal(
        served: List<ServedProvider>,
        withHookTarget: Boolean,
    ): Pair<StatePaths, TerminalDoor> {
        val log = LogSink {}
        val statePaths = StatePaths(envReader = EnvReader { null })
        val published = PublishedCatalog(
            CatalogFile(statePaths.modelCatalogFile, log),
            kotlinx.coroutines.Dispatchers.IO,
        )
        val hookTarget = if (withHookTarget) {
            val header = Files.createDirectories(statePaths.stateDir).resolve("turn-auth-header")
            Files.writeString(header, "Authorization: Bearer test\n")
            ResumeHookTarget(3096, AuthHeaderFile { header })
        } else {
            null
        }
        val providers = DesktopProviders(
            serving = ServingProviders { served },
            desktopOnly = ServingProviders { emptyList() },
            aliases = SelectorAliases(emptyList()),
            published = published,
        )
        val terminal = TerminalDoor(Topology(), statePaths, log)
        terminal.open(providers, "http://127.0.0.1:3096/door", hookTarget)
        return statePaths to terminal
    }

    private fun fakeChatGptProvider(): ServedProvider = object : ServedProvider {
        override val key: String = "codex"
        override val authKind: String = AuthKind.ChatgptOAuth.wire
        override val catalog: ModelCatalog = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            pinnedModel = "gpt-5.6-sol",
            models = listOf(ModelEntry(id = "gpt-5.6-sol", label = "GPT-5.6", contextWindow = 200_000L)),
            defaultContextWindow = 200_000L,
        )
        override val tiers: Map<String, String> = emptyMap()
        override val pinnedModel: String = "gpt-5.6-sol"
        override val dialect: String = "openai-responses"
        override val usage: HeadUsageSource = HeadUsageSource { UsageView(0L, 0, null) }
        override val usesLogin: Boolean = true
        override val forwardsClientAuth: Boolean = false
        override val maxRequestBytes: Int = 1_000_000
        override val requestReadTimeoutMs: Long = 10_000L
        override fun quotaFull(): QuotaFull? = null
        override suspend fun login(): ProviderLogin = ProviderLogin.Ready
        override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = Unit
        override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = Unit
    }
}
