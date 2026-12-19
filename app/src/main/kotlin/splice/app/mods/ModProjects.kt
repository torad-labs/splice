// NEW: Dec 18, 2026 — a trusted project's `.splice/mods` has the powers of the operator's `~/.splice/mods`, served
// only to that project's sessions. Claude Code's folder trust is the gate: under it Claude Code already runs the
// folder's `.mcp.json` servers and hooks unsandboxed as the user, so Splice is not stricter. An untrusted folder,
// home itself, and a session without a live registration of its own get nothing.
package splice.app.mods

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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

/** Names held by global mods, modes and the person's own MCP servers, which a project package yields. */
internal fun interface ReservedProjectNames {
    operator fun invoke(): Set<String>
}

/** Which trusted project folders this daemon serves, and which of them a session belongs to. */
internal class ModProjects(
    paths: StatePaths,
    private val log: LogSink,
    home: Path = UserHome.dir(paths.envReader),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    /** Names held by global mods, modes and the person's own MCP servers; a project package yields them. */
    private val reserved: ReservedProjectNames = ReservedProjectNames { emptySet() },
) {
    private val home = PathProbe.real(home)
    private val mods = paths.modSource
    private val record = paths.modsDir.toAbsolutePath().normalize().resolve(PROJECTS_FILE)
    private val registration = ProjectRegistration(home)
    private val roots = ProjectRoots()
    private val sessions = ConcurrentHashMap<String, Seen>()
    private val used = ConcurrentHashMap<Path, Long>()
    private val listeners = CopyOnWriteArrayList<ProjectServed>()

    @Volatile private var trust: Trust? = null
    private val loaded = loadRemembered()
    private val remembered = ConcurrentHashMap<Path, Set<String>>(loaded.names)
    private val assignments = mutableMapOf<Pair<Path, String>, String>()

    init {
        if (loaded.migrated) saveRemembered()
    }

    fun onServe(listener: ProjectServed) {
        listeners.add(listener)
    }

    /** The folders being served now. */
    fun active(): Set<Path> = used.keys.filter(::served).toSet()

    /** [root]'s project identity: a linked git worktree resolves to its trusted main checkout with `.splice/mods`;
     *  otherwise the real folder. */
    fun projectRoot(root: Path): Path {
        val real = PathProbe.real(root)
        val canonical = roots.canonical(real)
        if (canonical == real) return real
        if (!eligible(canonical) || !granted(canonical)) return real
        return canonical
    }

    /** [root]'s daemon name for a project package called [name]: the clean [name] unless a global mod, mode, person's
     *  MCP server or another project holds it; then `[name]-[repo-slug]` (with a count if that is taken too). */
    @Synchronized
    fun key(root: Path, name: String): String {
        val owner = projectRoot(root)
        return assignments.getOrPut(owner to name) { allocateName(owner, name, takenNames(owner)) }
    }

    private fun allocateName(owner: Path, name: String, taken: Set<String>): String {
        if (name !in taken) return name
        val slug = roots.slug(owner)
        var candidate = "$name-$slug"
        var count = 2
        while (candidate in taken) {
            candidate = "$name-$slug-$count"
            count++
        }
        return candidate
    }

    private fun takenNames(owner: Path): Set<String> {
        val names = HashSet<String>(reserved())
        remembered.forEach { (root, held) -> if (root != owner) names.addAll(held) }
        names.addAll(assignments.values)
        return names
    }

    /** The Desktop MCP server names remembered for trusted projects not in [excluding], resolved to the names the
     *  daemon would give them now. Re-checks folder existence and Claude Code's trust grant on every call so revoking
     *  trust or removing `.splice/mods` drops them. */
    fun rememberedServers(excluding: Set<Path>): Set<String> = remembered.entries
        .filter { (root, names) -> servesRemembered(root, names, excluding) }
        .flatMap { (root, names) -> advertisedNames(root, names) }
        .toSet()

    /** The trusted project folder whose remembered Desktop MCP list contains [name], if still eligible and trusted. */
    fun ownerOf(name: String): Path? = remembered.entries
        .firstOrNull { (root, names) -> rootHolds(root, names, name) }
        ?.key

    private fun servesRemembered(root: Path, names: Set<String>, excluding: Set<Path>): Boolean {
        if (names.isEmpty() || root in excluding) return false
        return eligible(root) && granted(root)
    }

    private fun rootHolds(root: Path, names: Set<String>, name: String): Boolean {
        if (names.isEmpty() || !eligible(root)) return false
        if (!granted(root)) return false
        return advertisedNames(root, names).contains(name)
    }

    /** [root]'s remembered names as the allocator would name its packages now, without claiming active assignments. */
    private fun advertisedNames(root: Path, names: Set<String>): List<String> {
        val taken = HashSet<String>(reserved())
        remembered.forEach { (other, held) -> if (other != root) taken.addAll(held) }
        val owner = projectRoot(root)
        return names.sorted().map { stored ->
            val chosen = allocateName(owner, stored, taken)
            taken.add(chosen)
            chosen
        }
    }

    /** Record the Desktop MCP server names an active, scanned project currently exposes. */
    fun recordDesktopServers(root: Path, names: Set<String>) {
        val real = PathProbe.real(root)
        val target = projectRoot(real)
        if (!trusted(real, target)) return
        val normalized = names.toSortedSet()
        val previous = remembered.put(target, normalized)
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
        val raw = seen.root ?: return null
        return projectRoot(raw).takeIf { serve(raw) }
    }

    /** Serve [root], a real path holding `.splice/mods`, while the operator trusts it. A linked worktree is served as
     *  its main checkout, so sessions in every worktree share one project. */
    fun serve(root: Path): Boolean {
        val real = PathProbe.real(root)
        val target = projectRoot(real)
        if (!trusted(real, target)) return false
        val now = clock()
        val wasServed = used.put(target, now)?.let { now - it < PROJECT_IDLE_MS } == true
        if (!wasServed) {
            log("[mods] serving the trusted project ${target.fileName}\n")
            if (remembered.putIfAbsent(target, emptySet()) == null) saveRemembered()
            listeners.forEach { it(target) }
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
        val real = PathProbe.real(root)
        val target = projectRoot(real)
        val last = used[target] ?: return false
        if (clock() - last >= PROJECT_IDLE_MS) return false
        return trusted(real, target)
    }

    private fun resolve(session: String): Path? = Cancellables.runCatchingBestEffort {
        registration.folder(session)
    }.getOrElse {
        HandledFailures.record("mods.project.session", it)
        null
    }

    private fun eligible(root: Path): Boolean =
        root.parent != null && root != home && Files.isDirectory(root.resolve(mods), NOFOLLOW_LINKS)

    /** [target], the project identity of [real], holds mods and is trusted; a folded worktree also needs [real]'s
     *  trust. */
    private fun trusted(real: Path, target: Path): Boolean {
        if (!eligible(target) || !granted(target)) return false
        return target == real || granted(real)
    }

    private fun loadRemembered(): Remembered {
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) return Remembered(emptyMap(), false)
        val parsed = Cancellables.runCatchingBestEffort {
            JsonScalars.objectOrNull(Json, Files.readString(record))
        }.onFailure { HandledFailures.record("mods.projects.read_record", it) }.getOrNull()
            ?: return Remembered(emptyMap(), false)
        var migrated = false
        val collected = linkedMapOf<Path, MutableSet<String>>()
        parsed.entries.forEach { (key, value) ->
            if (rememberEntry(key, value, collected)) migrated = true
        }
        val resolved = resolveLoadedNames(collected)
        return Remembered(resolved.names, migrated || resolved.renamed)
    }

    /** Folds one stored project entry into [collected], canonicalizing its root and migrating legacy names; whether it
     *  changed. */
    private fun rememberEntry(
        key: String,
        value: JsonElement?,
        collected: MutableMap<Path, MutableSet<String>>,
    ): Boolean {
        val raw = PathProbe.spelled(key)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved) ?: return true
        var migrated = false
        val target = projectRoot(raw)
        if (target != raw) migrated = true
        val written = (value as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        val names = written.map { name ->
            val clean = ModNames.migratedProjectName(name)
            if (clean != null) migrated = true
            clean ?: name
        }
        val prior = collected[target]
        if (prior != null) migrated = true
        val into = prior ?: sortedSetOf<String>().also { collected[target] = it }
        into.addAll(names)
        return migrated
    }

    /** Loaded names are unique across roots; a duplicate left by legacy migration gives later roots a repo slug. */
    private fun resolveLoadedNames(collected: Map<Path, Set<String>>): Resolved {
        val holders = HashMap<String, Path>()
        var renamed = false
        val names = linkedMapOf<Path, Set<String>>()
        collected.toSortedMap().forEach { (root, held) ->
            val kept = sortedSetOf<String>()
            held.sorted().forEach { name ->
                val chosen = if (holders.containsKey(name)) {
                    renamed = true
                    allocateName(root, name, holders.keys)
                } else {
                    name
                }
                holders[chosen] = root
                kept.add(chosen)
            }
            names[root] = kept.toSet()
        }
        return Resolved(names, renamed)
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
            }.onFailure { HandledFailures.record("mods.project.claude_json_stamp", it) }.getOrNull()
        }
        val known = held?.takeIf { it.stamp == stamp }
        val verdict = known?.roots?.get(root)
            ?: Cancellables.runCatchingBestEffort { registration.granted(root) }
                .onFailure { HandledFailures.record("mods.projects.trust_check", it) }
                .getOrDefault(false)
        trust = Trust(stamp, now, known?.roots.orEmpty() + (root to verdict))
        return verdict
    }

    private data class Remembered(val names: Map<Path, Set<String>>, val migrated: Boolean)

    private data class Resolved(val names: Map<Path, Set<String>>, val renamed: Boolean)

    private data class Seen(val root: Path?, val at: Long)

    private data class Trust(val stamp: Pair<FileTime, Long>?, val at: Long, val roots: Map<Path, Boolean>)
}
