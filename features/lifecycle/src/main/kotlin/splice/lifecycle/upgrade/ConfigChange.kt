// A rollback can set unsupported settings aside, but never without a backup or over someone else's edit.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import splice.core.topology.toml.TomlKind
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import splice.storage.io.TopologyFileTarget
import splice.topology.ConfigParts
import splice.topology.TopologyBackup
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal const val CONFIG_ASIDE_PREFIX = "# set aside for "

/** One reversible edit. Both writes compare under the same lock as a save from Settings. */
internal class ConfigChange(
    private val path: Path,
    private val before: String,
    private val after: String,
    private val output: TerminalOutput,
) {
    fun apply(env: EnvReader): Upgraded<Unit> = try {
        val backup = TopologyBackup(TopologyStatePaths(env).current().configBackupsDir)
        TopologyFileLock.held(path) {
            val target = TopologyFileTarget.of(path)
            if (Files.readString(target) != before) {
                Upgraded.Refused("$path changed during the check. Run the command again to check the new file.")
            } else {
                val saved = backup.of(path)
                output.line("  Saved $path at $saved. To restore, remove the '$CONFIG_ASIDE_PREFIX…: ' prefixes.")
                SecureFile.writeAtomic0600(target, after)
                Upgraded.Ok(Unit)
            }
        }
    } catch (failure: IOException) {
        Upgraded.Refused("could not set the settings aside in $path: ${SafeFailureText.render(failure)}")
    }

    fun undo() {
        try {
            TopologyFileLock.held(path) {
                val target = TopologyFileTarget.of(path)
                if (Files.readString(target) == after) {
                    SecureFile.writeAtomic0600(target, before)
                    output.line("  Restored $path.")
                } else {
                    output.line("  $path changed after the switch. Kept that edit instead of restoring the backup.")
                }
            }
        } catch (failure: IOException) {
            output.line("  Could not restore $path: ${SafeFailureText.render(failure)}. The backup is kept.")
        }
    }
}

/** A line refers to the original file: commenting never shifts another statement's line number. */
internal class TrialSettings(private val text: String, private val version: String) {
    private val parts = ConfigParts(text)
    private val selected = linkedMapOf<String, Int>()
    private val finding = Regex("""^  - (.+) \(line (\d+)\): .+""")

    fun next(said: String): String? {
        val count = selected.size
        for (line in said.lineSequence().filter { it.startsWith("  - ") }) {
            val match = finding.matchEntire(line) ?: return null
            val number = match.groupValues[2].toIntOrNull() ?: return null
            val part = setting(number, match.groupValues[1]) ?: return null
            selected[part] = number
        }
        if (selected.size == count) return null
        return parts.commented(selected.keys, "$CONFIG_ASIDE_PREFIX$version: ")
    }

    private fun setting(line: Int, name: String): String? {
        val entry = parts.at(line)?.takeIf { it.closed && it.kind == TomlKind.KEY } ?: return null
        val root = entry.path.first()
        if (root == "server" || root == "share") return root
        // A table could own histories that the older release would delete as soon as the table disappeared.
        if (entry.path.size <= 2 && root in listOf("providers", "heads")) return null
        val key = entry.path.joinToString(".")
        if (key in listOf("daemon.control_port", "daemon.state_dir", "defaults.controlPort")) return null
        return key.takeIf { it == name.replace("\"", "").replace("'", "") }
    }

    fun explanation(): String = buildString {
        appendLine("$version does not accept these settings in splice.toml:")
        selected.forEach { (part, line) ->
            append("  line $line  $part")
            if (part == "server" || part == "share") append(" (the whole listener will be off)")
            appendLine()
        }
        append("They would stay in the file as comments. Splice saves a backup first.")
    }
}
