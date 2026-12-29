// NEW: Dec 18, 2026 — a trusted project's `.splice/mods` has the powers of the operator's `~/.splice/mods`, served
// only to that project's sessions. Claude Code's folder trust is the gate: under it Claude Code already runs the
// folder's `.mcp.json` servers and hooks unsandboxed as the user, so Splice is not stricter. An untrusted folder,
// home itself, and a session without a live registration of its own get nothing.
package splice.mods

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// why: a turn emits many events; re-read Claude Code's registrations for a session at most this often.
private const val SESSION_TTL_MS = 5_000L

// why: keep the session cache bounded under many short sessions; a session forgotten early is only read again.
private const val SESSION_CACHE = 1_024

// why: a project no session has used for this long stops serving, as an idle hosted MCP server does.
private const val PROJECT_IDLE_MS = 30 * 60 * 1_000L

// Remember served trusted project roots and their last advertised Desktop MCP server names so Desktop keeps them
// across daemon restarts and idle expiry, waking them on demand while trust and `.splice/mods` still hold.
private const val PROJECTS_FILE = "projects.json"

/** Told the first time a trusted project folder is served. */
internal fun interface ProjectServed {
    public operator fun invoke(root: Path)
}

/** Names held by global mods, modes and the person's own MCP servers, which a project package yields. */
public fun interface ReservedProjectNames {
    public operator fun invoke(): Set<String>
}

/** Which trusted project folders this daemon serves, and which of them a session belongs to. */
public class ModProjects(
    paths: StatePaths,
    private val log: LogSink,
    private val registration: ProjectTrust,
    home: Path = UserHome.dir(paths.envReader),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    /** Names held by global mods, modes and the person's own MCP servers; a project package yields them. */
    private val reserved: ReservedProjectNames = ReservedProjectNames { emptySet() },
) {
    private val home = PathProbe.real(home)
    private val mods = paths.modSource
    private val record = ProjectsFile(paths.modsDir.toAbsolutePath().normalize().resolve(PROJECTS_FILE))
    private val roots = ProjectRoots()
    private val sessions = ConcurrentHashMap<String, Seen>()
    private val used = ConcurrentHashMap<Path, Long>()
    private val listeners = CopyOnWriteArrayList<ProjectServed>()

    @Volatile private var trust: Trust? = null
    private val remembered = ConcurrentHashMap<Path, Set<String>>()
    private val assignments = mutableMapOf<Pair<Path, String>, String>()

    init {
        val loaded = loadRemembered()
        remembered.putAll(loaded.names)
        if (loaded.migrated) record.save(remembered)
    }

    internal fun onServe(listener: ProjectServed) {
        listeners.add(listener)
    }

    /** The folders being served now. */
    public fun active(): Set<Path> = used.keys.filter(::served).toSet()

    /** The git repository identity of [root]: the main checkout for any linked worktree when either checkout is
     *  trusted, even when the main checkout's current branch lacks `.splice/mods`. Sibling worktrees therefore share
     *  one identity and never mint separate worktree-slugged connector names. */
    public fun repoIdentity(root: Path): Path {
        val real = PathProbe.real(root)
        val canonical = roots.canonical(real)
        if (canonical == real) return real
        return if (granted(canonical) || granted(real)) canonical else real
    }

    /** The git repository identity of a session's [cwd] (walking up to its enclosing checkout), or null. */
    public fun repoForCwd(cwd: String): Path? = Cancellables.runCatchingBestEffort {
        ProjectCwdLookup(home, mods).enclosingRoot(cwd)?.takeIf(::granted)?.let(::repoIdentity)
    }.onFailure { HandledFailures.record("mods.project.cwd_repo", it) }.getOrNull()

    /** [root]'s project identity: a linked git worktree resolves to its trusted main checkout with `.splice/mods`;
     *  when the main checkout's current branch lacks `.splice/mods`, sibling worktrees fold into the already-served
     *  (or already-remembered) eligible worktree of the same repository so only one folder is watched per repo. */
    public fun projectRoot(root: Path): Path {
        val real = PathProbe.real(root)
        val canonical = roots.canonical(real)
        if (eligible(canonical) && granted(canonical)) return canonical
        val sibling = (used.keys.asSequence() + remembered.keys.asSequence())
            .firstOrNull { roots.canonical(it) == canonical && eligible(it) && granted(it) }
        return sibling ?: real
    }

    /** [root]'s daemon name for a project package called [name]: the clean [name] unless a global mod, mode, person's
     *  MCP server or another project holds it; then `[name]-[repo-slug]` (with a count if that is taken too). */
    @Synchronized
    public fun key(root: Path, name: String): String {
        val owner = repoIdentity(root)
        return assignments.getOrPut(owner to name) {
            ProjectNameAllocator(roots).allocate(owner, name, takenNames(owner))
        }
    }

    private fun takenNames(owner: Path): Set<String> {
        val names = HashSet<String>(reserved())
        remembered.forEach { (root, held) -> if (repoIdentity(root) != owner) names.addAll(held) }
        assignments.forEach { (key, value) -> if (key.first != owner) names.add(value) }
        return names
    }

    /** The Desktop MCP server names remembered for trusted projects not in [excluding], resolved to the names the
     *  daemon would give them now. Re-checks folder existence and Claude Code's trust grant on every call so revoking
     *  trust or removing `.splice/mods` drops them. */
    public fun rememberedServers(excluding: Set<Path>): Set<String> = remembered.entries
        .filter { (root, names) -> names.isNotEmpty() && root !in excluding && eligible(root) && granted(root) }
        .flatMap { (root, names) -> advertisedNames(root, names) }
        .toSet()

    /** The trusted project folder whose remembered Desktop MCP list contains [name], if still eligible and trusted. */
    public fun ownerOf(name: String): Path? = remembered.entries
        .firstOrNull { (root, names) -> rootHolds(root, names, name) }
        ?.key

    private fun rootHolds(root: Path, names: Set<String>, name: String): Boolean {
        if (names.isEmpty() || !eligible(root)) return false
        if (!granted(root)) return false
        return advertisedNames(root, names).contains(name)
    }

    /** [root]'s remembered names as the allocator would name its packages now, without claiming active assignments. */
    private fun advertisedNames(root: Path, names: Set<String>): List<String> {
        val owner = repoIdentity(root)
        val taken = HashSet<String>(reserved())
        remembered.forEach { (other, held) -> if (repoIdentity(other) != owner) taken.addAll(held) }
        return names.sorted().map { stored ->
            val chosen = ProjectNameAllocator(roots).allocate(owner, stored, taken)
            taken.add(chosen)
            chosen
        }
    }

    /** Record the Desktop MCP server names an active, scanned project currently exposes. */
    public fun recordDesktopServers(root: Path, names: Set<String>) {
        val real = PathProbe.real(root)
        val target = projectRoot(real)
        if (!trusted(real, target)) return
        val normalized = names.toSortedSet()
        val previous = remembered.put(target, normalized)
        if (previous != normalized) record.save(remembered)
    }

    /** The trusted project folder of [session], served from now on, or null. */
    public fun root(session: String?): Path? {
        if (session.isNullOrBlank()) return null
        val now = clock()
        val seen = sessions[session]?.takeIf { now - it.at < SESSION_TTL_MS } ?: Seen(resolve(session), now).also {
            if (sessions.size >= SESSION_CACHE) sessions.clear()
            sessions[session] = it
        }
        val raw = seen.root ?: return null
        return admitted(raw)
    }

    /** Serve [root], a real path holding `.splice/mods`, while the operator trusts it. A linked worktree is served as
     *  its main checkout, so sessions in every worktree share one project. */
    public fun serve(root: Path): Boolean = admitted(root) != null

    /** As [serve]: the project [root] is served as from now on, or null. Until a repository's first worktree is
     *  served, [projectRoot] can name another folder than this chooses. */
    public fun admitted(root: Path): Path? {
        val real = PathProbe.real(root)
        // One at a time from finding the project to counting it: of two sibling worktrees first used together, the
        // second then finds the first.
        val (target, begun) = synchronized(this) {
            val target = projectRoot(real)
            if (!trusted(real, target)) return null
            val now = clock()
            val begins = used.put(target, now)?.let { now - it < PROJECT_IDLE_MS } != true
            if (begins) {
                log("[mods] serving the trusted project ${target.fileName}\n")
                if (remembered.putIfAbsent(target, emptySet()) == null) record.save(remembered)
            }
            target to begins
        }
        // Told outside this lock: a listener stops the mods of projects let go, and a mod that is ending holds its own
        // lock as it asks for its name here.
        if (begun) listeners.forEach { it(target) }
        return target
    }

    /** Serve the folder a client launched or started a session in, [cwd] as the client spelled it. */
    public fun started(cwd: String) {
        Cancellables.runCatchingBestEffort {
            ProjectCwdLookup(home, mods).enclosingRoot(cwd)?.let(::serve)
        }
            .onFailure { HandledFailures.record("mods.project.launch", it) }
    }

    /** Whether a tool [root] offered a session in [folder] may run: the operator still trusts both folders. The call
     *  counts as use, so a project does not go idle under a long turn. */
    public fun allows(root: Path, folder: Path): Boolean {
        val real = PathProbe.real(folder)
        return trusted(real, root).also { if (it) serve(real) }
    }

    /** Whether [root] still serves: trusted, holding its folder, and used within the idle window. */
    public fun served(root: Path): Boolean {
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
        val parsed = record.read() ?: return Remembered(emptyMap(), false)
        var migrated = false
        val collected = linkedMapOf<Path, MutableSet<String>>()
        parsed.entries.forEach { (key, value) ->
            if (rememberEntry(key, value, collected)) migrated = true
        }
        val resolved = ProjectNameAllocator(roots).resolveLoaded(collected)
        return Remembered(resolved.names, migrated || resolved.renamed)
    }

    /** Folds one stored project entry into [collected], canonicalizing its root and migrating legacy names; whether it
     *  changed. Sibling worktrees of the same git repository fold into one entry even when the main checkout lacks
     *  `.splice/mods`. */
    private fun rememberEntry(
        key: String,
        value: JsonElement?,
        collected: MutableMap<Path, MutableSet<String>>,
    ): Boolean {
        val raw = PathProbe.spelled(key)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved) ?: return true
        val repo = repoIdentity(raw)
        val target = collected.keys.firstOrNull { repoIdentity(it) == repo } ?: projectRoot(raw)
        val slugSuffix = if (raw != repo) "-${roots.slug(raw)}" else null
        val normalized = ProjectNameMigration(slugSuffix).normalize(value)
        val prior = collected[target]
        val into = prior ?: sortedSetOf<String>().also { collected[target] = it }
        into.addAll(normalized.names)
        return target != raw || prior != null || normalized.migrated
    }

    /** Session registrations may be cached, but a changed or withdrawn grant takes effect on the next lookup. */
    private fun granted(root: Path): Boolean {
        val held = trust
        val file = home.resolve(".claude.json")
        val stamp = if (!Files.exists(file, NOFOLLOW_LINKS)) {
            null
        } else {
            Cancellables.runCatchingBestEffort {
                Files.getLastModifiedTime(file, NOFOLLOW_LINKS) to Files.size(file)
            }.onFailure { HandledFailures.record("mods.project.claude_json_stamp", it) }.getOrNull()
        }
        if (stamp == null) {
            trust = null
            return false
        }
        val known = held?.takeIf { it.stamp == stamp }
        val verdict = known?.roots?.get(root)
            ?: Cancellables.runCatchingBestEffort { registration.granted(root) }
                .onFailure { HandledFailures.record("mods.projects.trust_check", it) }
                .getOrDefault(false)
        trust = Trust(stamp, known?.roots.orEmpty() + (root to verdict))
        return verdict
    }

    private data class Remembered(val names: Map<Path, Set<String>>, val migrated: Boolean)

    private data class Seen(val root: Path?, val at: Long)

    private data class Trust(val stamp: Pair<FileTime, Long>, val roots: Map<Path, Boolean>)
}

/** The projects served before, each with its Desktop server names, as [file] keeps them between daemons. */
private class ProjectsFile(private val file: Path) {
    private val saving = ReentrantLock()

    fun read(): JsonObject? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        return Cancellables.runCatchingBestEffort { JsonScalars.objectOrNull(Json, Files.readString(file)) }
            .onFailure { HandledFailures.record("mods.projects.read_record", it) }
            .getOrNull()
    }

    /** One save at a time, each reading [projects] as it begins, so the file ends as the newest names and not as an
     *  older copy written last. */
    fun save(projects: Map<Path, Set<String>>): Unit = saving.withLock {
        val body = buildJsonObject {
            projects.entries.sortedBy { it.key.toString() }.forEach { (root, names) ->
                put(root.toString(), JsonArray(names.sorted().map(::JsonPrimitive)))
            }
        }
        Cancellables.runCatchingBestEffort {
            Files.createDirectories(file.parent)
            SecureFile.writeAtomic0600(file, body.toString())
        }.onFailure { HandledFailures.record("mods.projects.write_record", it) }
    }
}

private class ProjectNameAllocator(private val roots: ProjectRoots) {
    data class Resolved(val names: Map<Path, Set<String>>, val renamed: Boolean)

    fun allocate(owner: Path, name: String, taken: Set<String>): String {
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

    /** Loaded names are unique across roots; a duplicate left by legacy migration gives later roots a repo slug. */
    fun resolveLoaded(collected: Map<Path, Set<String>>): Resolved {
        val holders = HashMap<String, Path>()
        var renamed = false
        val names = linkedMapOf<Path, Set<String>>()
        collected.toSortedMap().forEach { (root, held) ->
            val kept = sortedSetOf<String>()
            held.sorted().forEach { name ->
                val chosen = if (holders.containsKey(name)) {
                    renamed = true
                    allocate(root, name, holders.keys)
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
}

private class ProjectNameMigration(private val slugSuffix: String?) {
    data class Normalized(val names: List<String>, val migrated: Boolean)

    fun normalize(value: JsonElement?): Normalized {
        var migrated = false
        val names = (value as? JsonArray).orEmpty().mapNotNull(JsonScalars::str).map { raw ->
            val unhashed = ModNames.migratedProjectName(raw)
            val candidate = unhashed ?: raw
            val unslugged = stripSlug(candidate)
            if (unhashed != null || unslugged != null) migrated = true
            unslugged ?: candidate
        }
        return Normalized(names, migrated)
    }

    private fun stripSlug(name: String): String? {
        val suffix = slugSuffix ?: return null
        return if (name.endsWith(suffix) && name.length > suffix.length) name.removeSuffix(suffix) else null
    }
}

private class ProjectCwdLookup(private val home: Path, private val mods: Path) {
    fun enclosingRoot(cwd: String): Path? {
        val start = PathProbe.spelled(cwd)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved) ?: return null
        var current: Path? = start
        while (current != null && current != home) {
            if (hasRepoMarker(current)) return current
            current = current.parent
        }
        return null
    }

    private fun hasRepoMarker(dir: Path): Boolean =
        Files.exists(dir.resolve(".git"), NOFOLLOW_LINKS) || Files.isDirectory(dir.resolve(mods), NOFOLLOW_LINKS)
}
