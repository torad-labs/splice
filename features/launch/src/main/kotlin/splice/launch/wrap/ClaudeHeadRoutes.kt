// NEW: V4-129 — GET /api/claude-head, POST /api/claude-head/{wrap,unwrap} (FEATURES.md §6, 4.12).
// The wrap/unwrap MECHANICS (the shim swap and its state file) live in splice.client.wrap.WrappedHead; this
// file is the HTTP surface plus the one check only the daemon can make — that the splice-owned Claude head
// (`claude`) is configured, since a wrapped `claude` launches exactly that head (V4-445: the launch
// carries its settings; wrap itself writes nothing into ~/.claude). "no pool, no isolation, no un-link on a
// wrapped head" (the row title): this route reads no head state beyond whether that one head exists, through
// the LaunchHeads port (LAYOUT-01).
package splice.launch.wrap

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.client.GlobalSettings
import splice.client.wrap.ClaudeHeadStatus
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapProfile
import splice.client.wrap.WrapResult
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.util.JsonScalars
import splice.http.JsonBody
import splice.launch.LaunchHeads
import splice.launch.LaunchReplies
import splice.launch.recipe.DoorNow
import splice.storage.io.PathProbe
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** The one head wrap targets (app/src/main/resources/splice.example.toml): the splice-owned Claude head, which a
 *  launch through the wrapped `claude` runs over the operator's own config. Keyed `claude` since Nov 13, 2026
 *  (there is no such thing as claude-splice on this computer, only Claude): it was
 *  `claude-splice`, a second name for the one Claude every session runs, and the console drew Claude Code's own
 *  login under it as one more account to remove.
 *  V4-129 review: internal, because a launch THROUGH the wrapped `claude` (LaunchRoutes) runs this
 *  same head, and the two must never name different ones. */
internal const val CLAUDE_HEAD_KEY = "claude"

public class ClaudeHeadRoutes(
    private val heads: LaunchHeads,
    home: Path = UserHome.dir(),
    private val wrappedHead: WrappedHead = WrapProfile(TopologyStatePaths(homeDir = home).current()).head(),
    /** The door, read at each wrap since the daemon assigns it after the routes are built; null where there is none. */
    private val door: DoorNow = DoorNow { null },
) {
    public suspend fun status(call: ApplicationCall) {
        call.respondText(statusJson(wrappedHead.status()), ContentType.Application.Json)
    }

    public suspend fun wrap(call: ApplicationCall) {
        // door-default (docs/specs/door-default.md, decision 8): a wrapped `claude` on the door launches no head, so
        // linking it needs only the door.
        if (heads.byKey(CLAUDE_HEAD_KEY) == null && door()?.onDoor() != true) {
            respondUnconfigured(call)
            return
        }
        when (val result = wrappedHead.wrap()) {
            // An empty body: the console and `splice setup` read the status, then the GET.
            is WrapResult.Ok -> call.respondText("{}", ContentType.Application.Json)
            is WrapResult.Refused -> respondRefused(call, result.reason)
        }
    }

    public suspend fun unwrap(call: ApplicationCall) {
        val result = wrappedHead.unwrap()
        call.respondText(buildJsonObject { put("said", result.said) }.toString(), ContentType.Application.Json)
    }

    public suspend fun use(call: ApplicationCall) {
        val path = JsonScalars.str(JsonBody().parse(call), "path")?.let(PathProbe::spelled)
            ?: return respondRefused(call, "name the path to Claude Code")
        when (val result = wrappedHead.use(path)) {
            is WrapResult.Ok -> call.respondText(statusJson(result.status), ContentType.Application.Json)
            is WrapResult.Refused -> respondRefused(call, result.reason)
        }
    }

    private suspend fun respondUnconfigured(call: ApplicationCall) {
        call.respondText(
            LaunchReplies.errorJson(
                "the '$CLAUDE_HEAD_KEY' head is not configured and claude is not on the door, so a wrapped claude " +
                    "would launch nothing",
            ),
            ContentType.Application.Json,
            HttpStatusCode.ServiceUnavailable,
        )
    }

    private suspend fun respondRefused(call: ApplicationCall, reason: String) {
        call.respondText(LaunchReplies.errorJson(reason), ContentType.Application.Json, HttpStatusCode.Conflict)
    }

    /** What the Models strip shows: whether `claude` is wrapped, what plain `claude` resolves to (null when nothing
     *  on PATH answers to it), and where the shim sits. */
    private fun statusJson(status: ClaudeHeadStatus): String = buildJsonObject {
        put("mode", status.mode)
        put("resolves_to", status.resolvesTo)
        put("shim_path", status.shimPath)
        val program = wrappedHead.claude()
        put("real_path", (program as? ClaudeToRun.Wrapped)?.path ?: status.realBinaryPath)
        put("settings_problem", GlobalSettings(wrappedHead.ownHome().configDir.parent).problem())
        if (program is ClaudeToRun.Lost) {
            put("problem", program.reason)
            putJsonArray("found") { program.found.forEach { add(JsonPrimitive(it.toString())) } }
        }
    }.toString()
}
