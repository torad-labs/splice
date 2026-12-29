package splice.mods.run

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.LogSink
import splice.mods.ModProjects
import splice.mods.install.InstalledMods
import splice.mods.install.ModFolderSource
import splice.mods.install.ModProject
import splice.mods.install.ProjectModFiles
import splice.storage.config.StatePaths
import java.nio.file.Path
import java.util.function.Supplier

// why: each served project polls its folder; bound the scanners one daemon runs.
private const val MAX_PROJECT_FOLDERS = 64

/** Opens a folder watch that shares the runner's roster, catalog and lock, for the global folder and each project. */
internal class ModFolderWatches(
    private val runner: ModRunner,
    private val installed: InstalledMods,
    private val roster: MutableMap<String, ModSupervisor>,
    private val catalog: ModSurfaceCatalog,
    private val log: LogSink,
) {
    fun open(source: ModFolderSource): ModFolderWatch = ModFolderWatch(source, runner, installed, roster, catalog, log)

    /** Runs [change] while no watch publishes or withdraws a package. */
    fun <T> locked(change: Supplier<T>): T = synchronized(runner) { change.get() }
}

/** Each trusted project's `.splice/mods`, watched as the global folder is from the first session served there. */
public class ModProjectFolders internal constructor(
    private val paths: StatePaths,
    public val projects: ModProjects,
    private val watches: ModFolderWatches,
    private val log: LogSink,
) {
    private val folders = mutableMapOf<Path, ModFolderWatch>()
    private var scope: CoroutineScope? = null

    /** Watch every project served from now on, and those already served. */
    internal fun start(scope: CoroutineScope) {
        synchronized(folders) { this.scope = scope }
        projects.onServe(::watch)
        projects.active().forEach(::watch)
    }

    /** A fenced watch no longer observes removals: its processes are disconnecting for handover or stop.
     *  Nor is a listing complete while packages are still starting, or withdrawn until the project is trusted again. */
    public fun canRecord(root: Path, ready: Set<String>): Boolean {
        val watch = synchronized(folders) { folders[root]?.takeIf { scope != null } } ?: return false
        return watch.complete && watch.serving().all { it.mod.name in ready || it.job.isCompleted }
    }

    /** Wait, at most [ms], until [root]'s packages have loaded or failed: the first turn there already has them. */
    public suspend fun ready(root: Path, ms: Long) {
        val watch = watch(root) ?: return
        withTimeoutOrNull(ms) {
            watch.awake()
            watch.serving().forEach { it.settled.await() }
        }
    }

    /** Stop watching; the packages each folder was still starting or retiring, for the runner to stop. */
    internal fun fence(): List<ModSupervisor> = synchronized(folders) {
        scope = null
        folders.values.flatMap(ModFolderWatch::fence)
    }

    internal suspend fun join(): Unit = synchronized(folders) { folders.values.toList() }.forEach { it.job?.join() }

    private fun watch(root: Path): ModFolderWatch? {
        val idle = mutableListOf<ModSupervisor>()
        // The runner's lock first, as its own fence takes them. A folder is let go and its packages withdrawn under
        // both, so one served again meanwhile is watched anew only after that.
        val opened = watches.locked { synchronized(folders) { open(root, idle) } }
        idle.distinct().forEach { it.stop("idle") }
        return opened
    }

    /** The watch of [root], opened where it has none; [idle] takes what the folders let go for it leave to stop. */
    private fun open(root: Path, idle: MutableList<ModSupervisor>): ModFolderWatch? {
        val running = scope ?: return null
        folders[root]?.let { return it }
        if (folders.size >= MAX_PROJECT_FOLDERS) {
            val unused = folders.keys.filter { !projects.served(it) }
            unused.mapNotNull(folders::remove).flatMapTo(idle, ModFolderWatch::release)
        }
        if (folders.size >= MAX_PROJECT_FOLDERS) {
            log("[mods] not serving ${root.fileName}: too many projects\n")
            return null
        }
        val source = ModFolderSource(paths, ProjectModFiles(root, paths, projects), ModProject(root, projects))
        return watches.open(source).also {
            folders[root] = it
            it.start(running)
        }
    }
}
