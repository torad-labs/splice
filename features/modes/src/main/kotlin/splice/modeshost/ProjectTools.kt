package splice.modeshost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.TOOL_NAME_MAX_LENGTH
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.modes.api.FoundMode
import splice.modes.api.ModeKind
import splice.modes.api.ModeTool
import splice.mods.ModNames
import splice.mods.install.ModRefusal
import splice.mods.run.ModRunner
import splice.mods.run.ModSurface
import splice.mods.ui.ModApp
import splice.mods.ui.ModUiReplies
import splice.storage.config.StatePaths
import java.nio.file.Path

// why: a project's first turn waits this long for its packages to load, so it is offered their tools.
private const val FIRST_LOAD_MS = 10_000L

/** A trusted project's own extensions at its sessions' door: its TypeScript mods' and archives' model tools, named
 *  `mcp__project_<server>__<tool>`, and its door modes' prompts. Only a session whose verified project root is the
 *  folder is offered them. The offer is that verification: a call it led to runs for the project it was made to, and
 *  is refused only when Claude Code no longer trusts the folder. */
public class ProjectTools(
    paths: StatePaths,
    boot: ModeBoot,
    private val runner: ModRunner,
    private val log: LogSink,
) {
    private val folders = checkNotNull(runner.projectFolders) { "the daemon's mod runner serves trusted projects" }
    private val projects = folders.projects

    /** The served projects' archives, for the routes, hooks and MCP servers beside these tools. */
    internal val jars: ProjectModes = boot.projectModes(paths, projects, log)

    internal suspend fun offer(session: AgentSession, head: String, modes: DaemonModes): AgentOffer {
        val raw = session.project?.root()?.path ?: return AgentOffer()
        val root = projects.projectRoot(raw)
        if (!projects.serve(raw)) return AgentOffer()
        folders.ready(root, FIRST_LOAD_MS)
        val caller = ModeSessions.caller(session.caller)
        val archives = caller?.let { asking -> jars.catalog(root).filter { modes.state(it, head, asking).on } }
            .orEmpty()
        val port = Port(root, raw, modes)
        val tools = runner.surfaces().filter { it.project?.root == root }.flatMap(port::mod) +
            archives.flatMap(port::archive)
        val prompts = archives.filter { it.manifest.kind == ModeKind.DOOR }.mapNotNull { it.prompt }
        return AgentOffer(tools.groupBy { it.name }.values.mapNotNull { it.singleOrNull() }, prompts)
    }

    private sealed class Target

    private class ModTarget(val surface: ModSurface, val tool: String) : Target()

    private class ArchiveTarget(val mode: FoundMode, val tool: ModeTool) : Target()

    /** One offer's tools to a session verified in [folder], answered by the same generation that declared them. */
    private inner class Port(
        private val root: Path,
        private val folder: Path,
        private val modes: DaemonModes,
    ) : AgentToolPort {
        private val targets = mutableMapOf<String, Target>()

        fun mod(surface: ModSurface): List<AgentOfferedTool> = ModApp(surface).tools("model").mapNotNull { tool ->
            val name = JsonScalars.str(tool, "name") ?: return@mapNotNull null
            offered(surface.server, name, tool["description"], tool["inputSchema"], ModTarget(surface, name))
        }

        fun archive(mode: FoundMode): List<AgentOfferedTool> = mode.tools.mapNotNull { tool ->
            val target = ArchiveTarget(mode, tool)
            offered(mode.manifest.server, tool.name, JsonPrimitive(tool.description), tool.schema, target)
        }

        private fun offered(
            server: String,
            tool: String,
            description: JsonElement?,
            schema: JsonElement?,
            target: Target,
        ): AgentOfferedTool? {
            val name = ModNames.offered("project_$server", tool)
            val text = JsonScalars.strIfString(description)
            if (schema !is JsonObject) return null
            if (name.length > TOOL_NAME_MAX_LENGTH || text.isBlank()) return null
            targets[name] = target
            return AgentOfferedTool(name, text, schema, "project: $tool", this, requestScoped = true)
        }

        override suspend fun offer(session: AgentSession): AgentOffer = AgentOffer()

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val target = targets[tool] ?: return AgentToolAnswer("this project has no tool $tool", true)
            if (!projects.allows(root, folder)) {
                log("[mods] refused $tool: Claude Code no longer trusts ${root.fileName}, or its mods folder is gone\n")
                return AgentToolAnswer(
                    "Claude Code no longer trusts ${root.fileName}, or its .splice/mods folder is gone. " +
                        "Trust the folder in Claude Code to use this tool.",
                    true,
                )
            }
            return try {
                when (target) {
                    is ModTarget -> mod(target, input, session)
                    is ArchiveTarget -> archive(target, input, session)
                }
            } catch (refused: ModRefusal) {
                AgentToolAnswer(refused.message.orEmpty(), true)
            }
        }

        private suspend fun mod(target: ModTarget, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val surface = target.surface
            val payload = buildJsonObject {
                put("caller", "model")
                put("session", session.id)
                put("server", surface.server)
                put("tool", target.tool)
                put("arguments", input)
            }
            val result = ModUiReplies(ModApp(surface)).tool(surface.request("tool.call", payload))
            val content = (result["content"] as? JsonArray).orEmpty()
            val text = content.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
            return AgentToolAnswer(text, result["isError"] == JsonPrimitive(true))
        }

        private fun archive(target: ArchiveTarget, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val mode = target.mode
            val store = modes.store(jars.store(root, mode))
            return ModeSessions.answer(mode, target.tool.name, input, session, store)
        }
    }
}
