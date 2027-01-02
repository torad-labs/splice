// NEW: Jan 2, 2027. The capability wall: which capability each thing a mod uses needs. A mod that uses something it was
// not granted keeps running; that one thing is withheld, and its row says what is missing and how to grant it.
package splice.mods.grant

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.mods.MOD_CONFIG_FIELD
import splice.mods.ModTools
import splice.mods.events.ModTurnEvents
import splice.mods.events.TAGGED_REQUEST
import splice.mods.run.ModLoad

private const val WATCH_SESSIONS = "watch-sessions"
private const val WATCH_TURNS = "watch-turns"
private const val ANSWER_TOOLS = "answer-tools"
private const val TOOL_CALL = "tool.call"

/** Either of these lets a mod act on a turn, so it may see the turn's events as well. */
private val actsOnTurns = setOf("change-requests", "read-bodies")

/** The events a mod answers, and what each needs. */
private val answering = mapOf("sessions.list" to "add-rows", "ui.render" to "draw-ui", "command.run" to "run-commands")

/** What a mod that has loaded uses, held against the capabilities it was [granted]. */
internal class ModWall(private val granted: Set<String>) {
    /** Of the events a mod watches, the ones it is sent. */
    fun watched(events: Set<String>): Set<String> =
        events.filter { event -> watching(event)?.let(::open) ?: true }.toSet()

    /** [loaded] with only the requests and tools the mod may answer. */
    fun answered(loaded: ModLoad.Ready): ModLoad.Ready {
        val tools = open(ANSWER_TOOLS)
        return loaded.copy(
            events = loaded.events.filter { event ->
                if (event == TOOL_CALL) tools else answering[event]?.let(::open) ?: true
            }.toSet(),
            tools = if (tools) loaded.tools else JsonArray(emptyList()),
        )
    }

    /** An offer for each capability the mod called [name] lacks for something in its [uses]. */
    fun missing(name: String, uses: Map<String, List<String>>): List<ModOffer> =
        uses.filterKeys { !open(it) }.toSortedMap().map { (capability, needed) -> ModOffer(name, capability, needed) }

    /** What a mod uses, in words, by the capability it needs: its events and tools, and what [manifest] asks for. */
    fun uses(loaded: ModLoad.Ready, manifest: JsonObject): Map<String, List<String>> {
        val watched = (loaded.observing ?: (loaded.events - answering.keys)).sorted()
            .mapNotNull { event -> watching(event)?.let { it to event } }
        val answered = loaded.events.sorted().mapNotNull { event -> answering[event]?.let { it to event } }
        val own = loaded.tools.map { ANSWER_TOOLS to "the tool ${named(it as? JsonObject)}" }
        val all = watched + answered + own + declared(manifest)
        return all.groupBy({ it.first }, { it.second })
    }

    private fun declared(manifest: JsonObject): List<Pair<String, String>> {
        val secrets = (manifest[MOD_CONFIG_FIELD] as? JsonObject).orEmpty()
            .filterValues { (it as? JsonObject)?.get("type") == JsonPrimitive("secret") }.keys
        return ModTools(manifest).splice.map { "splice-tools" to "the tool $it" } +
            secrets.map { "use-secrets" to "the secret setting $it" }
    }

    private fun named(tool: JsonObject?): String = JsonScalars.str(tool, "name").orEmpty()

    private fun watching(event: String): String? = when (event) {
        "session.start", "session.end" -> WATCH_SESSIONS
        in ModTurnEvents.names, TAGGED_REQUEST -> WATCH_TURNS
        else -> null
    }

    private fun open(capability: String): Boolean =
        capability in granted || (capability == WATCH_TURNS && actsOnTurns.any(granted::contains))
}
