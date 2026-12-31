// Choose the active conversation once, before computing the session identity, tool mappings or ACP pages.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.core.client.ActiveHistory

public class DoorOpeningHandoff {
    private val activeHistory = ActiveHistory()

    public fun active(request: JsonObject): JsonObject = activeHistory.project(request)

    internal fun systemPrefix(system: String?): String? =
        system?.takeIf { it.isNotBlank() }?.let { "System instructions:\n$it" }

    internal fun history(earlier: List<String>): String? =
        earlier.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = DOOR_HISTORY_PREFIX)
}

internal const val DOOR_HISTORY_PREFIX: String = "Conversation so far:\n\n"
