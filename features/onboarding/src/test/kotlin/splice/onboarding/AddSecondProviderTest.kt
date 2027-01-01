// A second provider through `splice add` (Nov 30, 2026, 0.7.0), as a person sees it: heads are not supported, so a
// second provider is its own `[providers.<key>]` block. One of the same profile at the same address joins the first
// one's family under its own key variable; one that signs in with a login would read the same login, so it is refused
// and the person is sent to the accounts page, where a second account on the provider they have belongs.
package splice.onboarding

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderFamilyRule
import splice.core.util.EnvReader
import splice.daemonclient.BoundDaemon
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.Path

class AddSecondProviderTest {
    private val env = EnvReader { name -> if (name in SECOND_KEYED) "k" else null }

    /** The providers a sign-in ran for. */
    private val logins = mutableListOf<String>()

    /** Every line the add printed. */
    private val said = mutableListOf<String>()

    @Test
    fun `a second provider lands beside the first, and one of the same profile joins its family`(@TempDir home: Path) =
        UserHome.within(home) {
            val profile = requireNotNull(AddProfiles().find("openrouter"))
            TopologyLoader.loadOrMaterialize(config())
            Files.writeString(config(), Files.readString(config()) + AddProfiles().toml(profile, "openrouter"))
            assertTrue(add(openRouter(profile), "openrouter", "--name", "or2"), said.toString())
            assertTrue(add(codex(), "codex"), said.toString())
            val topology = TopologyLoader.parse(Files.readString(config()))
            assertEquals(listOf("openrouter", "or2", "codex"), topology.providers.keys.toList())
            assertTrue(topology.heads.isEmpty(), "no head was written")
            val or2 = topology.providers.getValue("or2")
            assertEquals("openrouter", ProviderFamilyRule().of("or2", or2))
            assertEquals("OR2_API_KEY", or2.auth.env, "the second provider sends with its own key")
            assertEquals(topology.providers.getValue("openrouter").baseUrl, or2.baseUrl)
            assertEquals(listOf("codex"), logins)
        }

    @Test
    fun `a second login on a provider that signs in is refused and pointed at the accounts page`(@TempDir home: Path) =
        UserHome.within(home) {
            TopologyLoader.loadOrMaterialize(config())
            assertTrue(add(codex(), "codex"), said.toString())
            val before = Files.readString(config())
            said.clear()
            assertFalse(add(codex(), "codex", "--name", "work"))
            assertEquals(before, Files.readString(config()), "the refused add wrote nothing")
            val shown = said.joinToString("\n")
            assertTrue("add a second account on splice's accounts page" in shown, shown)
            assertEquals(listOf("codex"), logins, "the refused add asked for no sign-in")
        }

    @Test
    fun `an add takes the place of a table of its name that cannot be read, and leaves another broken one alone`(
        @TempDir home: Path,
    ) = UserHome.within(home) {
        TopologyLoader.loadOrMaterialize(config())
        val other = "\n[providers.other]\ndialect = 7\n"
        val broken = Files.readString(config()) + "\n[providers.codex]\ndialect = 7\n" + other
        Files.writeString(config(), broken)

        assertTrue(add(codex(), "codex"), said.toString())

        val topology = TopologyLoader.parse(Files.readString(config()))
        assertEquals(setOf("codex"), topology.providers.keys)
        assertEquals(listOf("providers.other"), topology.off.map { it.part })
        assertTrue(other in Files.readString(config()), "a table nobody named stays as it is written")
        val backups = Files.list(TopologyStatePaths(env).current().configBackupsDir).use { it.toList() }
        assertEquals(listOf(broken), backups.map(Files::readString), "the file as it was is kept")
        assertTrue(said.any { "in place of the one that was off" in it }, said.toString())
    }

    private fun config(): Path = TopologyLoader.configPath(env)

    /** `splice add <words> --yes` against [http], with no daemon running. */
    private fun add(http: AddHttp, vararg words: String): Boolean {
        val terminal = TerminalOutput { said += it }
        val ports = AddPorts(
            login = { key, provider, _ ->
                val default = checkNotNull(AuthKindRegistry.defaultAuthFileFor(provider.auth.kind))
                val file = Path.of(TopologyLoader.expandHome(default))
                Files.createDirectories(file.parent)
                Files.writeString(file, """{"tokens":{"access_token":"a","refresh_token":"r"}}""")
                logins += key
                true
            },
            restart = { true },
            daemonStatus = { BoundDaemon.Free },
            prompt = { _, default -> default },
        )
        val command = AddCommand(terminal, terminal, AddChecks(terminal, http), ports)
        return runBlocking { command.add(words.toList() + "--yes", env) }
    }

    /** OpenRouter answering every address the add asks, its model list carrying [profile]'s rows. */
    private fun openRouter(profile: AddProfile): AddHttp {
        val ids = profile.models.joinToString(",") { """{"id":"${it.id}"}""" }
        return AddHttp { _, url, _, _ ->
            AddHttpReply(200, if (url.endsWith("/models")) """{"data":[$ids]}""" else "{}")
        }
    }

    /** ChatGPT's Codex endpoint answering the add's address check. */
    private fun codex(): AddHttp = AddHttp { method, url, _, _ ->
        AddHttpReply(200, "{}").takeIf { "$method $url" == "GET https://chatgpt.com/backend-api/codex" }
    }
}

/** The API-key variables the fake environment holds. */
private val SECOND_KEYED = setOf("OPENROUTER_API_KEY", "OR2_API_KEY")
