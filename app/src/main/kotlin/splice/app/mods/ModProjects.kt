// NEW: Dec 18, 2026 — a trusted project's `.splice/mods` has the powers of the operator's `~/.splice/mods`, served
// only to that project's sessions. Claude Code's folder trust is the gate: under it Claude Code already runs the
// folder's `.mcp.json` servers and hooks unsandboxed as the user, so Splice is not stricter. An untrusted folder,
// home itself, and a session without a live registration of its own get nothing.
package splice.app.mods

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.app.desktop.ProjectRegistration
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

// why: a turn emits many events; re-read Claude Code's registrations for a session at most this often.
private const val SESSION_TTL_MS = 5_000L

// why: keep the session cache bounded under many short sessions.
private const val SESSION_CACHE = 1_024

// why: a project no session has used for this long stops serving, as an idle hosted MCP server does.
private const val PROJECT_IDLE_MS = 30 * 60 * 1_000L

// Remember served trusted project roots and their last advertised Desktop MCP server names so Desktop keeps them
// across daemon restarts and idle expiry, waking them on demand while trust and `.splice/mods` still hold.
private const val PROJECTS_FILE = "projects.json"

/** Told the first time a trusted project folder is served. */
internal fun interface ProjectServed {
    operator fun invoke(root: Path)
}

/** Which trusted project folders this daemon serves, and which of them a session belongs to. */
internal class ModProjects(
    paths: StatePaths,
    private val log: LogSink,
    home: Path = UserHome.dir(paths.envReader),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    private val home = PathProbe.real(home)
    private val mods = paths.modSource
    private val record = paths.modsDir.toAbsolutePath().normalize().resolve(PROJECTS_FILE)
    private val registration = ProjectRegistration(home)
    private val sessions = ConcurrentHashMap<String, Seen>()
    private val used = ConcurrentHashMap<Path, Long>()
    private val listeners = CopyOnWriteArrayList<ProjectServed>()
    private val remembered = ConcurrentHashMap<Path, Set<String>>(loadRemembered())

    @Volatile private var trust: Trust? = null

    fun onServe(listener: ProjectServed) {
        listeners.add(listener)
    }

    /** The folders being served now. */
    fun active(): Set<Path> = used.keys.filter(::served).toSet()

    /** The Desktop MCP server names remembered for trusted projects not in [excluding]. Re-checks folder existence
     *  and Claude Code's trust grant on every call so revoking trust or removing `.splice/mods` drops them. */
    fun rememberedServers(excluding: Set<Path>): Set<String> = remembered.entries
        .filter { (root, names) -> names.isNotEmpty() && root !in excluding && eligible(root) && granted(root) }
        .flatMap { it.value }
        .toSet()

    /** The trusted project folder whose remembered Desktop MCP list contains [name], if still eligible and trusted. */
    fun ownerOf(name: String): Path? = remembered.entries
        .firstOrNull { (root, names) -> name in names && eligible(root) && granted(root) }
        ?.key

    /** Record the Desktop MCP server names an active, scanned project currently exposes. */
    fun recordDesktopServers(root: Path, names: Set<String>) {
        if (!eligible(root) || !granted(root)) return
        val normalized = names.toSortedSet()
        val previous = remembered.put(root, normalized)
        if (previous != normalized) saveRemembered()
    }

    /** The trusted project folder of [session], served from now on, or null. */
    fun root(session: String?): Path? {
        if (session.isNullOrBlank()) return null
        val now = clock()
        val seen = sessions[session]?.takeIf { now - it.at < SESSION_TTL_MS } ?: Seen(resolve(session), now).also {
            if (sessions.size >= SESSION_CACHE) sessions.entries.removeIf { now - it.value.at >= SESSION_TTL_MS }
            sessions[session] = it
        }
        return seen.root?.takeIf(::serve)
    }

    /** Serve [root], a real path holding `.splice/mods`, while the operator trusts it. */
    fun serve(root: Path): Boolean {
        if (!eligible(root) || !granted(root)) return false
        val now = clock()
        val wasServed = used.put(root, now)?.let { now - it < PROJECT_IDLE_MS } == true
        if (!wasServed) {
            log("[mods] serving the trusted project ${root.fileName}\n")
            if (remembered.putIfAbsent(root, emptySet()) == null) saveRemembered()
            listeners.forEach { it(root) }
        }
        return true
    }

    /** Serve the folder a client launched or started a session in, [cwd] as the client spelled it. */
    fun started(cwd: String) {
        Cancellables.runCatchingBestEffort {
            PathProbe.spelled(cwd)?.takeIf { it.isAbsolute }?.toRealPath()?.let(::serve)
        }
            .onFailure { HandledFailures.record("mods.project.launch", it) }
    }

    /** Whether [root] still serves: trusted, holding its folder, and used within the idle window. */
    fun served(root: Path): Boolean {
        val last = used[root] ?: return false
        return clock() - last < PROJECT_IDLE_MS && eligible(root) && granted(root)
    }

    private fun resolve(session: String): Path? = Cancellables.runCatchingBestEffort {
        registration.folder(session)?.takeIf(::eligible)
    }.getOrElse {
        HandledFailures.record("mods.project.session", it)
        null
    }

    private fun eligible(root: Path): Boolean =
        root.parent != null && root != home && Files.isDirectory(root.resolve(mods), NOFOLLOW_LINKS)

    private fun loadRemembered(): Map<Path, Set<String>> {
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) return emptyMap()
        val parsed = Cancellables.runCatchingBestEffort {
            JsonScalars.objectOrNull(Json, Files.readString(record))
        }.onFailure { HandledFailures.record("mods.projects.read_record", it) }.getOrNull() ?: return emptyMap()
        return parsed.entries.mapNotNull { (key, value) ->
            val path = PathProbe.spelled(key)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved)
                ?: return@mapNotNull null
            val names = (value as? JsonArray).orEmpty().mapNotNull(JsonScalars::str).toSortedSet()
            path to names
        }.toMap()
    }

    private fun saveRemembered() {
        val body = buildJsonObject {
            remembered.entries.sortedBy { it.key.toString() }.forEach { (root, names) ->
                put(root.toString(), JsonArray(names.sorted().map(::JsonPrimitive)))
            }
        }
        Cancellables.runCatchingBestEffort {
            Files.createDirectories(record.parent)
            SecureFile.writeAtomic0600(record, body.toString())
        }.onFailure { HandledFailures.record("mods.projects.write_record", it) }
    }

    /** Read the grant again only when the operator's `.claude.json` has changed, and at most once per [SESSION_TTL_MS]:
     *  Claude Code rewrites that file often while it runs. */
    private fun granted(root: Path): Boolean {
        val now = clock()
        val held = trust
        if (held != null && now - held.at < SESSION_TTL_MS) held.roots[root]?.let { return it }
        val file = home.resolve(".claude.json")
        val stamp = if (!Files.exists(file, NOFOLLOW_LINKS)) {
            null
        } else {
            Cancellables.runCatchingBestEffort {
                Files.getLastModifiedTime(file, NOFOLLOW_LINKS) to Files.size(file)
            }.onFailure { HandledFailures.record("mods.projects.claude_json_stamp", it) }.getOrNull()
        }
        val known = held?.takeIf { it.stamp == stamp }
        val verdict = known?.roots?.get(root)
            ?: Cancellables.runCatchingBestEffort { registration.granted(root) }
                .onFailure { HandledFailures.record("mods.projects.trust_check", it) }
                .getOrDefault(false)
        trust = Trust(stamp, now, known?.roots.orEmpty() + (root to verdict))
        return verdict
    }

    private data class Seen(val root: Path?, val at: Long)

    private data class Trust(val stamp: Pair<FileTime, Long>?, val at: Long, val roots: Map<Path, Boolean>)
}
