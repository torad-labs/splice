package splice.app.modes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.app.mods.ModNames
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.TOOL_NAME_MAX_LENGTH
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.head.port.VerifiedProject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/** Project packages can answer only their own model tools. No routes, hooks, prompts, app visibility,
 *  sessions service or cross-session MCP registrations pass this boundary. */
internal class ProjectTools(private val paths: StatePaths, private val log: LogSink) {
    private val sandbox = ProjectSandbox(paths)
    private val accepted = ConcurrentHashMap<Scope, Map<Path, Package>>()
    private val admission = Semaphore(MAX_SCANS)

    fun offer(session: AgentSession, head: String): List<AgentOfferedTool> {
        val project = session.project?.root() ?: return emptyList()
        val root = project.path
        val folder = root.resolve(paths.modSource)
        val available = root != UserHome.dir(paths.envReader) && Files.isDirectory(folder)
        if (!available || !admission.tryAcquire()) return emptyList()
        return try {
            val scope = Scope(project, head, session.caller)
            Cancellables.runCatchingBestEffort { load(scope, folder, session) }.getOrElse {
                HandledFailures.record("project_mods.discovery", it, log)
                emptyList()
            }
        } finally {
            admission.release()
        }
    }

    private fun load(scope: Scope, folder: Path, session: AgentSession): List<AgentOfferedTool> {
        val sources = ProjectSources().read(folder, scope.root.directory)
        if (session.project?.root() != scope.root) return emptyList()
        val old = accepted[scope].orEmpty()
        val next = mutableMapOf<Path, Package>()
        sources.forEach { (path, source) ->
            val previous = old[path]
            val loaded = when {
                source == null -> previous
                previous?.source?.same(source) == true -> previous
                else -> Cancellables.runCatchingBestEffort {
                    check(session.project?.root() == scope.root)
                    val ready = sandbox.run(source, session, scope.head)
                    val worker = Package(scope, source, sandbox)
                    worker.declare(ready)
                    worker
                }.getOrElse {
                    HandledFailures.record("project_mods.validation", it, log)
                    log("[modes] project worker unavailable or invalid; replacement not activated\n")
                    previous
                }
            }
            if (loaded != null) next[path] = loaded
        }
        if (accepted.size >= CACHED_PROJECTS) accepted.keys.firstOrNull()?.let { accepted.remove(it) }
        accepted[scope] = next
        return next.values.flatMap { it.tools }.groupBy { it.name }.values.mapNotNull { it.singleOrNull() }
    }

    private data class Scope(val root: VerifiedProject, val head: String, val caller: String)

    private class Package(
        private val scope: Scope,
        val source: ProjectSource,
        private val sandbox: ProjectSandbox,
    ) : AgentToolPort {
        val tools = mutableListOf<AgentOfferedTool>()
        private val targets = mutableMapOf<String, Pair<String, String>>()

        fun declare(ready: JsonObject) {
            val server = JsonScalars.str(ready, "server")
            for (row in ready["tools"] as JsonArray) {
                val tool = row as JsonObject
                val owner = checkNotNull(server ?: JsonScalars.str(tool, "server"))
                val name = checkNotNull(JsonScalars.str(tool, "name"))
                require(ModNames.isToolName(owner) && ModNames.isToolName(name))
                val ui = (tool["_meta"] as? JsonObject)?.get("ui") as? JsonObject
                val visibility = ui?.get("visibility")
                if (visibility != null && JsonPrimitive("model") !in (visibility as? JsonArray).orEmpty()) continue
                val offered = ModNames.offered("project_$owner", name)
                require(offered.length <= TOOL_NAME_MAX_LENGTH)
                val schema = tool["inputSchema"] as JsonObject
                require(JsonScalars.str(schema, "type") == "object")
                val description = checkNotNull(JsonScalars.str(tool, "description"))
                require(description.isNotBlank() && targets.put(offered, owner to name) == null)
                tools.add(AgentOfferedTool(offered, description, schema, "project: $name", this, requestScoped = true))
            }
        }

        override fun offer(session: AgentSession): AgentOffer = AgentOffer(tools)

        override fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
            val target = targets[tool]?.takeIf { session.caller == scope.caller }
            if (target == null || session.project?.root() != scope.root) {
                return AgentToolAnswer("project tool is no longer authorized", true)
            }
            val request = buildJsonObject {
                put("type", "request")
                put("id", 1)
                put("name", "tool.call")
                putJsonObject("payload") {
                    put("session", session.id)
                    put("caller", "model")
                    put("server", target.first)
                    put("tool", target.second)
                    put("arguments", input)
                }
            }
            return Cancellables.runCatchingBestEffort {
                result(sandbox.run(source, session, scope.head, request))
            }.getOrElse {
                HandledFailures.record("project_mods.answer", it)
                AgentToolAnswer("project worker failed", true)
            }
        }

        private fun result(reply: JsonObject): AgentToolAnswer {
            val value = reply["value"] as? JsonObject ?: reply
            val content = value["content"] as? JsonArray
            val text = content?.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }?.joinToString("\n")
                ?: checkNotNull(JsonScalars.str(value, "text"))
            return AgentToolAnswer(text, value["isError"] == JsonPrimitive(true))
        }
    }
}

// why: keep bounded last-good snapshots; an offered package is retained independently until its turn ends.
private const val CACHED_PROJECTS = 4

// why: leave worker capacity for calls while loading new declarations.
private const val MAX_SCANS = 2
