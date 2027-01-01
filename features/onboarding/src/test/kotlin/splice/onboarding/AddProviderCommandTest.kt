// `splice add provider <file>` over a splice.toml that already holds something: the install replaces its own
// provider's tables, heads and door commands, and leaves every other table as it was.
package splice.onboarding

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.BoundDaemon
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private val STANDING = """
    [providers.ollama]
    dialect = "openai-chat"
    base_url = "https://ollama.example.invalid/v1"
    auth = { kind = "api-key", env = "OLLAMA_KEY" }

    [door.selector_aliases]
    "claude-old--" = "ollama"
""".trimIndent() + "\n"

private val DEFINITION = """
    [providers.team]
    dialect = "openai-chat"
    base_url = "https://team.example.invalid/v1"
    auth = { kind = "api-key", env = "TEAM_KEY" }

    [[providers.team.models]]
    id = "m"
    context_window = 128000

    [heads.team]
    provider = "team"
    port = 3101
    pinned_model = "m"

    [door.commands.team-code]
    head = "team"
""".trimIndent() + "\n"

class AddProviderCommandTest {
    private val env = EnvReader { null }
    private val said = mutableListOf<String>()

    private val command = AddProviderCommand(
        output = TerminalOutput { said += it },
        errors = TerminalOutput { said += it },
        ports = AddPorts(
            login = { _, _, _ -> error("an install signs nobody in") },
            restart = { error("no daemon is up") },
            daemonStatus = { BoundDaemon.Free },
            prompt = { _, default -> default },
        ),
        bindable = HeadPortBindable { true },
    )

    @Test
    fun `an install keeps the selector aliases already in the file`(@TempDir home: Path) {
        val definition = Files.writeString(home.resolve("team.toml"), DEFINITION)
        UserHome.within(home) {
            val config = TopologyLoader.configPath(env)
            Files.createDirectories(config.parent)
            Files.writeString(config, STANDING)

            assertTrue(runBlocking { command.add(listOf(definition.toString()), env) }, said.joinToString("\n"))

            val installed = TopologyLoader.parse(Files.readString(config))
            assertEquals(setOf("ollama", "team"), installed.providers.keys)
            assertEquals(setOf("team-code"), installed.door.commands.keys)
            assertEquals(mapOf("claude-old--" to "ollama"), installed.door.selectorPrefixes)
        }
    }
}
