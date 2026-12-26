// NEW: a failed settings read must not quietly remove permissions or hooks from a head.
package splice.client

import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopSettingsRead
import splice.client.desktop.SettingsRead
import splice.client.models.ClaudeModelSettings
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

public enum class BrokenSettings { LAST, NONE }

public class SettingsQuestion(
    public val file: Path,
    public val reason: String,
    public val hasLast: Boolean,
) : IOException(reason)

internal data class InheritedSettings(
    val origins: JsonObject,
    val settings: JsonObject,
    val warning: String? = null,
) {
    fun recorded(next: JsonObject): JsonObject {
        val last = if (warning == null) settings else origins[LAST_GOOD] ?: return next
        return JsonObject(next + (LAST_GOOD to last))
    }
}

private const val LAST_GOOD = "last_good"

/** The only settings snapshot kept is the subset a shared head actually inherits. */
public class GlobalSettings(home: Path) {
    private val path = home.resolve(Keys.VANILLA_DIR).resolve(Keys.SETTINGS_FILE_NAME)
    private val empty = JsonObject(emptyMap())

    public fun problem(): String? = (read() as? SettingsRead.Unreadable)?.why

    internal fun inherited(origins: JsonObject, shared: Boolean, answer: BrokenSettings?): InheritedSettings {
        if (!shared) return InheritedSettings(origins, empty)
        return when (val current = read()) {
            SettingsRead.Absent -> InheritedSettings(origins, empty)
            is SettingsRead.Held -> {
                val carried = ClaudeModelSettings.inherited(current.file)
                val hooks = current.file.filterKeys { it == Keys.HOOKS }
                InheritedSettings(origins, JsonObject(carried + hooks))
            }
            is SettingsRead.Unreadable -> choose(origins, current.why, answer)
        }
    }

    private fun read(): SettingsRead {
        val result = DesktopSettingsRead(path).read()
        return if (result == SettingsRead.Absent && Files.isSymbolicLink(path)) {
            SettingsRead.Unreadable("$path points at a missing file")
        } else {
            result
        }
    }

    private fun choose(origins: JsonObject, why: String, answer: BrokenSettings?): InheritedSettings {
        val last = origins[LAST_GOOD] as? JsonObject
        return when {
            answer == BrokenSettings.NONE ->
                InheritedSettings(origins, empty, "$why; starting without shared permissions and hooks")
            answer == BrokenSettings.LAST && last != null ->
                InheritedSettings(origins, last, "$why; using the last good settings, without later changes")
            else -> throw SettingsQuestion(path, why, last != null)
        }
    }
}
