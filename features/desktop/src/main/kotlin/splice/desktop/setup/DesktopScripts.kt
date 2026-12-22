package splice.desktop.setup

import splice.client.mcp.CLAUDE_PLUGIN_DIR
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

/** The Claude Code mod that runs a GPT script's tool calls inside the session (`[desktop] client_scripts`). A Desktop
 *  Code session on the door loads this folder as it starts. */
internal class DesktopScripts(private val paths: StatePaths) {
    val folder: Path = paths.stateDir.resolve("splice-scripts").toAbsolutePath()
    private val files = mapOf(
        "plugin.json" to folder.resolve(CLAUDE_PLUGIN_DIR).resolve("plugin.json"),
        "hooks.json" to folder.resolve("hooks").resolve("hooks.json"),
        "register.ts" to folder.resolve("hooks").resolve("register.ts"),
    )

    /** A running session reloads a mod whose file is written, so a file that already reads right is left alone. */
    fun lay(port: Int) {
        val values = mapOf(
            "@steps@" to "http://127.0.0.1:$port/hooks/scripts",
            "@auth_file@" to TurnKey(MgmtKey(paths)).headerFile().toAbsolutePath().toString(),
        )
        files.forEach { (name, file) ->
            val asset = checkNotNull(Thread.currentThread().contextClassLoader.getResource("splice-scripts/$name"))
            val text = values.entries.fold(asset.readText()) { body, (mark, value) -> body.replace(mark, word(value)) }
            Files.createDirectories(file.parent)
            if (PathProbe.text(file) != text) SecureFile.writeAtomic0600(file, text)
        }
    }

    fun remove(): Boolean {
        val removed = files.values.map(Files::deleteIfExists).any { it }
        // A Path is an Iterable of its own names, so plus() on a list would add those names instead of the folder.
        files.values.map { it.parent }.distinct().forEach(Files::deleteIfExists)
        Files.deleteIfExists(folder)
        return removed
    }

    // The marks stand inside single-quoted strings of the module.
    private fun word(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")
}
