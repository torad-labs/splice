// NEW: desktop-door (docs/specs/desktop-door.md, decision 4); desktop-full (df-features). `splice desktop` in words: what
// the daemon says of the door, a line for each thing a person asks of it, the mode Claude Desktop is in first, and
// what of Desktop works on splice in that mode.
package splice.setup.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars

/** `splice desktop` in words. */
internal class DesktopSaid(private val out: TerminalOutput) : DoorSaid {
    override fun state(state: JsonObject) {
        out.line("Desktop: ${JsonScalars.str(state, "mode_said") ?: "off"}${reopen(state)}")
        servers(state)
        // desktop-remote-door: on another machine's door, that door serves Claude (Splice), and this one's lineup is
        // not what it lists.
        val remote = state["remote_door"] as? JsonObject
        if (remote == null) ownDoor(state) else otherDoor(remote)
    }

    /** The MCP servers Desktop's chats and projects have, on the gateway, and when they wait for a reopen. */
    private fun servers(state: JsonObject) {
        val names = (state["mcp_servers"] as? JsonArray)?.mapNotNull(JsonScalars::str) ?: return
        val unread = JsonScalars.str(state, "mcp_servers_loaded") == "false"
        val reopen = " (changed since Claude Desktop last started; quit and reopen it to load them)"
        out.line("MCP servers: ${names.joinToString().ifEmpty { "none" }}${if (unread) reopen else ""}")
    }

    /** Claude (Splice) on another machine's door, [remote]: where, and where its models are listed. */
    private fun otherDoor(remote: JsonObject) {
        val machine = text(remote, "machine")
        out.line("Door: ${text(remote, "url")} ($machine's), through this machine's relay")
        out.line("Models: what $machine's door serves; `splice share status` there lists them")
    }

    /** This machine's door: its address, the default model, the models, what is left out, the features, and the last
     *  turn sent. */
    private fun ownDoor(state: JsonObject) {
        out.line("Door: ${JsonScalars.str(state, "door").orEmpty()}")
        out.line("Default model: ${JsonScalars.str(state, "default_model") ?: "none: no provider is in the door"}")
        val models = (state["models"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        out.line(if (models.isEmpty()) "Models: none" else "Models:")
        models.forEach { m ->
            out.line("  ${text(m, "model")}  ${text(m, "label")}  (${text(m, "provider")})")
        }
        val left = (state["left_out"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (left.isNotEmpty()) out.line("Left out:")
        left.forEach { h ->
            out.line("  ${text(h, "provider")}: ${text(h, "reason")}")
        }
        features(state)
        val last = state["last_turn"] as? JsonObject
        if (last == null) {
            out.line("Last turn sent: none yet")
        } else {
            val asked = JsonScalars.str(last, "model_asked")
            val ran = JsonScalars.str(last, "model")
            val session = JsonScalars.str(last, "session_id")?.let { " in session $it" }.orEmpty()
            val on = text(last, "provider")
            out.line("Last turn sent: ${text(last, "at")} on $on$session, asked $asked, sent as $ran")
        }
    }

    /** Each of Desktop's backend-dependent features in the mode it is in (app for gateway modes, standard otherwise),
     *  working or why not (df-features). */
    private fun features(state: JsonObject) {
        val rawMode = JsonScalars.str(state, "mode")
        val mode = if (rawMode == "app" || rawMode == "side_by_side") "app" else "standard"
        val features = (state["features"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { text(it, "mode") == mode }
        if (features.isEmpty()) return
        out.line("Features ($mode mode):")
        features.forEach { f ->
            val why = JsonScalars.str(f, "reason")?.let { " ($it)" }.orEmpty()
            out.line("  ${text(f, "name")}: ${text(f, "state")}$why")
        }
    }

    /** What to do for Desktop to read what splice changed, when it has not yet. */
    private fun reopen(state: JsonObject): String = when {
        JsonScalars.str(state, "relaunched") == "false" ->
            "; no request from Claude Desktop yet; if it was already open, quit and reopen it"
        JsonScalars.str(state, "picker_current") == "false" ->
            "; the picker changed since Claude Desktop last read it, so quit and reopen Claude Desktop to see it"
        else -> ""
    }

    private fun text(from: JsonObject, key: String): String = JsonScalars.str(from, key).orEmpty()
}
