package splice.modeshost

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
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
import splice.mods.install.ModWithdrawn
import splice.mods.run.ModRunner
import splice.mods.run.ModSuccessor
import splice.mods.run.ModSurface
import splice.mods.ui.ModApp
import splice.mods.ui.ModUiReplies
import splice.storage.config.StatePaths
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Path
import java.util.UUID

// why: a project's first turn waits this long for its packages to load, so it is offered their tools. After a restart
// the previous daemon's copies first answer the calls they have, each within 12 s, and take up to 5 s to stop.
private const val FIRST_LOAD_MS = 20_000L

// why: a call whose mod restarted waits this long for it: as FIRST_LOAD_MS, and ten seconds for the mod to load.
private const val RELOAD_MS = 30_000L
private const val RELOAD_POLL_MS = 250L // why: a changed folder is scanned every 750 ms, and nothing tells the end

/** A trusted project's own extensions at its sessions' door: its TypeScript mods' and archives' model tools, named
 *  `mcp__project_<server>__<tool>`, and its door modes' prompts. Only a session whose verified project root is the
 *  folder is offered them. The offer is that verification: a call it led to runs for the project it was made to, and
 *  is refused only when Claude Code no longer trusts the folder. A call whose mod stopped before it was handed the
 *  request goes to the copy that takes its place: this daemon's, or the next one's when splice restarted. */
public class ProjectTools(
    paths: StatePaths,
    boot: ModeBoot,
    private val runner: ModRunner,
    private val log: LogSink,
    private val waiter: Waiter = ProcessWaiter(),
) {
    private val folders = checkNotNull(runner.projectFolders) { "the daemon's mod runner serves trusted projects" }
    private val projects = folders.projects

    /** The served projects' archives, for the routes, hooks and MCP servers beside these tools. */
    internal val jars: ProjectModes = boot.projectModes(paths, projects, log)

    /** Whether this daemon's mods run, so it can answer for the one before it. */
    internal val serving: Boolean get() = runner.serving

    internal suspend fun offer(session: AgentSession, head: String, modes: DaemonModes): AgentOffer {
        val raw = session.project?.root()?.path ?: return AgentOffer()
        return offered(raw, session, head, modes)
    }

    /** The answer to [call], whose session the daemon that offered the tool verified: here, or in this process before
     *  its mod restarted. The project's mods are waited for. */
    internal suspend fun answer(call: ProjectToolCall, modes: DaemonModes): AgentToolAnswer {
        val folder = Path.of(call.folder)
        if (!projects.serve(folder)) return untrusted(call.tool, folder)
        val session = AgentSession(call.session, call.sessionFolder, call.head, call.model, call.caller)
        val port = withTimeoutOrNull(RELOAD_MS) { loaded(call, folder, session, modes) }
            ?: return AgentToolAnswer(
                "${call.tool} did not come back within ${RELOAD_MS / 1000} s after its mod or splice restarted.",
                true,
            )
        return try {
            port.once(call.tool, call.input, session)
        } catch (refused: ModRefusal) {
            // SAFE-RENDER-EXEMPT[2026-12-29]: a ModRefusal holds splice's own words, written to be shown.
            AgentToolAnswer(refused.message.orEmpty(), true)
        }
    }

    private suspend fun loaded(call: ProjectToolCall, folder: Path, session: AgentSession, modes: DaemonModes): Port {
        while (true) {
            val tool = offered(folder, session, call.head, modes).tools.firstOrNull { it.name == call.tool }
            (tool?.source as? Port)?.let { return it }
            waiter.wait(RELOAD_POLL_MS)
        }
    }

    private fun untrusted(tool: String, folder: Path): AgentToolAnswer {
        log("[mods] refused $tool: Claude Code no longer trusts ${folder.fileName}, or its mods folder is gone\n")
        return AgentToolAnswer(
            "Claude Code no longer trusts ${folder.fileName}, or its .splice/mods folder is gone. " +
                "Trust the folder in Claude Code to use this tool.",
            true,
        )
    }

    private suspend fun offered(raw: Path, session: AgentSession, head: String, modes: DaemonModes): AgentOffer {
        val root = projects.projectRoot(raw)
        if (!projects.serve(raw)) return AgentOffer()
        folders.ready(root, FIRST_LOAD_MS)
        val caller = ModeSessions.caller(session.caller)
        val archives = caller?.let { asking -> jars.catalog(root).filter { modes.state(it, head, asking).on } }
            .orEmpty()
        val port = Port(root, raw, head, modes)
        val tools = runner.surfaces().filter { it.project?.root == root }.flatMap(port::mod) +
            archives.flatMap(port::archive)
        val prompts = archives.filter { it.manifest.kind == ModeKind.DOOR }.mapNotNull { it.prompt }
        return AgentOffer(tools.groupBy { it.name }.values.mapNotNull { it.singleOrNull() }, prompts)
    }

    private sealed class Target

    private class ModTarget(val surface: ModSurface, val tool: String) : Target()

    private class ArchiveTarget(val mode: FoundMode, val tool: ModeTool) : Target()

    /** One offer's tools to a session verified in [folder], answered by the generation that declared them while it
     *  runs. */
    private inner class Port(
        private val root: Path,
        private val folder: Path,
        private val head: String,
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
            return AgentOfferedTool(
                name,
                text,
                schema,
                "project: $tool",
                this,
                requestScoped = true,
                outlivesHandOver = true,
            )
        }

        override suspend fun offer(session: AgentSession): AgentOffer = AgentOffer()

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
            if (!projects.allows(root, folder)) return untrusted(tool, root)
            val next = runner.successor
            return try {
                if (next == null) once(tool, input, session) else relayed(next, tool, input, session)
            } catch (gone: ModWithdrawn) {
                log("[mods] ${SafeFailureText.render(gone)}; $tool waits for the copy that takes its place\n")
                again(tool, input, session)
            } catch (refused: ModRefusal) {
                // SAFE-RENDER-EXEMPT[2026-12-29]: a ModRefusal holds splice's own words, written to be shown.
                AgentToolAnswer(refused.message.orEmpty(), true)
            }
        }

        /** The answer of the generation that made the offer. */
        suspend fun once(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer =
            when (val target = targets[tool]) {
                null -> AgentToolAnswer("this project has no tool $tool", true)
                is ModTarget -> mod(target, input, session)
                is ArchiveTarget -> archive(target, input, session)
            }

        /** The mod stopped before it was handed the call: splice is restarting, or only the mod is. */
        private suspend fun again(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val next = runner.successor
            return if (next == null) {
                this@ProjectTools.answer(call(tool, input, session), modes)
            } else {
                relayed(next, tool, input, session)
            }
        }

        private suspend fun relayed(next: ModSuccessor, tool: String, input: JsonObject, session: AgentSession) =
            ProjectToolRelay(next, log).answer(call(tool, input, session))

        private fun call(tool: String, input: JsonObject, session: AgentSession) = ProjectToolCall(
            UUID.randomUUID().toString(),
            "$folder",
            tool,
            input,
            session.id,
            session.folder,
            head,
            session.model,
            session.caller,
        )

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
            val text = content.mapNotNull { item -> renderContentBlock(item as? JsonObject) }.joinToString("\n")
            return AgentToolAnswer(text, result["isError"] == JsonPrimitive(true))
        }

        private fun renderContentBlock(item: JsonObject?): String? {
            if (item == null) return null
            return when (JsonScalars.str(item, "type")) {
                "resource_link" -> {
                    val uri = JsonScalars.str(item, "uri") ?: return null
                    val name = JsonScalars.str(item, "name")?.takeIf(String::isNotBlank)
                    if (name != null) "$name: $uri" else uri
                }
                else -> JsonScalars.str(item, "text")
            }
        }

        private fun archive(target: ArchiveTarget, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val mode = target.mode
            val store = modes.store(jars.store(root, mode))
            return ModeSessions.answer(mode, target.tool.name, input, session, store)
        }
    }
}
