// The person's own Claude files the materializer tests start from, and the spec of the head they launch.
package splice.client

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

internal class MaterializerSeed {
    /** Everything a head may share, less the session registry and the transcripts. */
    val policy = ClaudePolicy(
        share = setOf("settings", "mcps", "agents", "commands", "skills", "hooks", "plugins", "CLAUDE.md"),
        isolate = emptySet(),
    )
    val statusline = "\"/usr/bin/curl\" -s :3096/statusline"

    fun global(home: Path, commands: Boolean = true) {
        val folder = home.resolve(".claude")
        Files.createDirectories(folder.resolve("agents"))
        if (commands) Files.createDirectories(folder.resolve("commands"))
        folder.resolve("settings.json").writeText("""{"theme":"dark","permissions":{"allow":["Bash"]}}""")
        folder.resolve("CLAUDE.md").writeText("global rules")
        home.resolve(".claude.json").writeText(
            """{"mcpServers":{"fs":{"command":"x"}},"verbose":true,"theme":"dark","extra":"keepme"}""",
        )
    }

    fun spec(configDir: Path) = MaterializeSpec(configDir, policy, statusline)
}
