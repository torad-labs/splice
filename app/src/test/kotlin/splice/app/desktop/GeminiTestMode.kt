package splice.app.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.turn.ToolSurfacePolicy
import splice.core.util.LogSink
import splice.harness.capabilities.HarnessInputs
import splice.harness.capabilities.HeadHarness
import splice.harness.capabilities.WorkerKeys
import splice.modes.api.FoundMode
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeHook
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeHooks
import splice.modes.api.ModeKind
import splice.modes.api.ModeManifest
import splice.modes.api.ModeOffer
import splice.modes.api.ModeSurfaceRequest
import splice.modes.api.ModeTool
import splice.modes.api.ModeToolSurface
import splice.modes.api.ModeToolSurfaceProvider
import splice.modeshost.DaemonModes
import splice.modeshost.ModePolicyResolver
import splice.modeshost.ModeTools
import splice.modeshost.ModesNow
import splice.provider.antigravity.ANTIGRAVITY_KEY
import java.nio.file.Path
import splice.modeshost.ModeHooks as DoorHooks

/** A Desktop-only door tool whose notice and answer both identify the requesting session. */
internal class GeminiTestMode(state: Path) : Mode, ModeHooks, ModeToolSurfaceProvider {
    private val name = "mcp__example__read"
    private val offer = ModeOffer(false, emptyList(), emptyList(), emptyList(), listOf(ModeCaller.DESKTOP))
    private val mode = FoundMode(
        ModeManifest("example", "example", "example", javaClass.name, listOf("read"), ModeKind.DOOR, offer),
        listOf(ModeTool("read", "original", JsonObject(emptyMap()), null, name)),
        emptyList(),
        null,
        this,
        listOf(ModeHook(ModeHookMoment.REQUEST, 5, true, null)),
    )
    private val catalog = ModeCatalog(listOf(mode), emptyList(), emptyList())
    private val modes = DaemonModes(catalog, emptyMap(), emptyList(), state)
    val policies = ModePolicyResolver(ModesNow { modes }).desktop()

    fun direct(scope: CoroutineScope) = HeadHarness().direct(
        ANTIGRAVITY_KEY,
        HarnessInputs(
            emptyList(),
            null,
            WorkerKeys { null },
            tools = ModeTools(modes, ANTIGRAVITY_KEY),
            hooks = DoorHooks(modes, ANTIGRAVITY_KEY),
        ),
        scope,
        LogSink {},
    )

    override fun toolSurface(request: ModeSurfaceRequest): ModeToolSurface? =
        if (request.sessionId == "denied") ModeToolSurface(ToolSurfacePolicy(denyTools = listOf(name))) else null

    override fun hook(call: ModeHookCall): ModeHookAnswer {
        val tools = call.body.getValue("tools") as JsonArray
        val tool = tools.singleOrNull { it.jsonObject["name"] == JsonPrimitive(name) } ?: return ModeHookAnswer.Pass
        if (call.session.id == "refuse") return ModeHookAnswer.Refuse("refused here")
        val notice = JsonPrimitive("notice-${call.session.id}")
        val updated = JsonObject(tool.jsonObject + ("description" to notice))
        val kept = if (call.session.id == "remove") tools - tool else tools.map { if (it == tool) updated else it }
        return ModeHookAnswer.Rewrite(JsonObject(call.body + ("tools" to JsonArray(kept))))
    }

    override fun answer(call: ModeCall): ModeAnswer =
        if (call.input["action"] == JsonPrimitive("inbox") && call.tool == "read") {
            ModeAnswer.Text("answer-${call.session.id}")
        } else {
            ModeAnswer.Error("wrong call")
        }
}
