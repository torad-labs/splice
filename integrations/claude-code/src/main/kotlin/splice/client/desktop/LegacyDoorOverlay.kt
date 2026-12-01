package splice.client.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.client.HookSettings
import splice.client.Keys
import splice.client.login.HookScriptFiles
import splice.sessions.registry.LaunchMarker
import java.nio.file.Path

/** Older launches saved only the effective settings. The scripts staged in the private door hook directory
 *  belong to the launch, even when the new version no longer installs the same script or matcher. */
public class LegacyDoorOverlay(private val hookDir: Path) {
    public fun callerSettings(merged: JsonObject): JsonObject {
        val caller = (merged - LaunchMarker.SPLICE_LAUNCH_KEY - DESKTOP_PICKER).toMutableMap()
        val events = caller[Keys.HOOKS] as? JsonObject ?: return JsonObject(caller)
        caller[Keys.HOOKS] = JsonObject(
            events.mapValues { (_, entries) ->
                if (entries is JsonArray) JsonArray(HookSettings.userEntries(entries, ::isGenerated)) else entries
            },
        )
        return JsonObject(caller)
    }

    private fun isGenerated(command: String): Boolean {
        val script = command.substringAfterLast('/').removeSuffix("'")
        if (!SCRIPT_NAME.matches(script)) return false
        val path = hookDir.resolve(script).toString()
        return command == path || command == HookScriptFiles.shellSingleQuote(path)
    }
}

private val SCRIPT_NAME = Regex("splice-[a-zA-Z0-9_-]+\\.sh")
