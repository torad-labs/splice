package splice.desktop.setup

import splice.client.mcp.CLAUDE_PLUGIN_DIR
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

/** A Claude Code mod splice ships among its resources, in the folder [source], and lays on disk with its own values. */
internal class ModAssets(private val source: String) {
    /** The mod's manifest, hooks and module laid in [folder], [values] written over their marks. */
    public fun lay(folder: Path, values: Map<String, String>) {
        val hooks = folder.resolve("hooks")
        write(folder.resolve(CLAUDE_PLUGIN_DIR).resolve("plugin.json"), text("plugin.json", values))
        write(hooks.resolve("hooks.json"), text("hooks.json", values))
        write(hooks.resolve("register.ts"), text("register.ts", values))
    }

    /** The asset [name] with each mark of [values] replaced. The marks stand inside single-quoted strings. */
    public fun text(name: String, values: Map<String, String>): String {
        val asset = checkNotNull(Thread.currentThread().contextClassLoader.getResource("$source/$name"))
        return values.entries.fold(asset.readText()) { body, (mark, value) -> body.replace(mark, quoted(value)) }
    }

    /** A running session reloads a mod whose file is written, so a file that already reads right is left alone. */
    public fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        if (PathProbe.text(file) != text) SecureFile.writeAtomic0600(file, text)
    }

    private fun quoted(value: String): String = value
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
}
