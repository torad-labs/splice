package splice.mods.run

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.mods.MOD_MANIFEST_PATH
import splice.mods.install.InstalledMod
import splice.mods.install.InstalledMods
import splice.mods.install.ModEntry
import splice.mods.install.ModFolderSource
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.nio.file.Path

// Sample metadata, not contents, between edits. This also catches creation or replacement of the root itself.
private const val FOLDER_SCAN_MS = 750L

/** One scanner owns observations. Publication, management changes and the handover fence share the runner lock. */
internal class ModFolderWatch(
    private val source: ModFolderSource,
    private val runner: ModRunner,
    private val installed: InstalledMods,
    private val roster: MutableMap<String, ModSupervisor>,
    private val catalog: ModSurfaceCatalog,
    private val log: LogSink,
    private val ticker: Ticker = ProcessTicker(),
) {
    private val seen = mutableMapOf<Path, Map<Path, ModEntry>>()
    private val errors = mutableMapOf<Path, String>()
    private val blocked = mutableMapOf<Path, String>()
    private val changed = mutableSetOf<Path>()

    // Packages whose manifest the last look did not find.
    private val unnamed = mutableSetOf<Path>()
    private val pending = mutableMapOf<Path, ModSupervisor>()
    private val retiring = mutableSetOf<ModSupervisor>()
    private var stopped = false

    // Whether the last look left a package for the next one, because its previous process is still stopping.
    private var postponed = false
    var job: Job? = null
        private set

    // Whether the last look found the folder served and postponed no package in it. An idle or untrusted project's
    // packages are withdrawn, and only a look begun after it is served again finds them.
    private val found = MutableStateFlow(false)

    /** Whether the packages here are all the folder has: none is withdrawn or left for the next look. */
    val complete: Boolean get() = found.value

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            do {
                Cancellables.runCatchingBestEffort { look() }
                    .onFailure { log("[mods] folder discovery: ${SafeFailureText.render(it)}\n") }
            } while (ticker.awaitTick(FOLDER_SCAN_MS))
        }
    }

    private fun look() {
        // Trust can be withdrawn while the folder is listed, which lists nothing: so it is read on both sides.
        val asked = served()
        val children = source.children().toSet()
        val served = asked && served()
        if (!served) found.value = false
        scan(children)
        val complete = served && !postponed
        val completed = complete && !found.value
        found.value = complete
        // Even an empty folder can withdraw a remembered project connector.
        if (completed && source.project != null) catalog.invalidate()
    }

    private fun served(): Boolean = source.project?.served() != false

    /** Waits for a look at the folder begun while it was served, the first look included. */
    suspend fun awake() {
        found.first { it }
    }

    /** The packages this folder serves now, starting or running. */
    fun serving(): List<ModSupervisor> = synchronized(runner) { roster.values.filter(::ours) + pending.values }

    // Each watched folder withdraws only its own packages: the global folder's or one project's.
    private fun ours(supervisor: ModSupervisor): Boolean =
        supervisor.mod.generation != null && supervisor.mod.project?.root == source.project?.root

    private fun scan(children: Set<Path>) {
        synchronized(runner) {
            if (stopped) return
            postponed = false
            seen.keys.removeAll(changed)
            changed.clear()
            retiring.removeAll { it.job.isCompleted }
            val missing = roster.values.filter { ours(it) && Path.of(it.mod.source) !in children }
            missing.forEach(::withdraw)
            (pending.keys - children).forEach(::discard)
        }
        seen.keys.retainAll(children)
        errors.keys.retainAll(children)
        blocked.keys.retainAll(children)
        unnamed.retainAll(children)
        for (path in children) {
            if (job?.isCancelled == true) return
            Cancellables.runCatchingBestEffort { inspect(path) }.onFailure { failure ->
                synchronized(runner) {
                    if (path in pending) seen.remove(path)
                    discard(path)
                }
                val why = SafeFailureText.render(failure)
                if (errors.put(path, why) != why) log("[mods] cannot load ${path.fileName}: $why\n")
            }
        }
    }

    private fun inspect(path: Path) {
        val stamp = source.stamp(path)
        if (!synchronized(runner) { needsStage(path, stamp) }) return
        if (Path.of(MOD_MANIFEST_PATH) !in stamp) {
            seen.remove(path)
            // A package being replaced has no manifest for a moment, so only a second look without one is a removal.
            if (!unnamed.add(path)) withdrawFrom(path)
            return
        }
        unnamed.remove(path)
        seen[path] = stamp
        blocked.remove(path)
        val mod = source.stage(path, stamp)
        errors.remove(path)
        var owned = false
        try {
            synchronized(runner) { owned = !stopped && launch(path, mod) }
        } finally {
            if (!owned) mod.generation?.close()
        }
    }

    private fun withdrawFrom(path: Path): Unit = synchronized(runner) {
        if (stopped) return
        roster.values.filter { ours(it) && it.mod.source == path.toString() }.forEach(::withdraw)
    }

    private fun needsStage(path: Path, stamp: Map<Path, ModEntry>): Boolean {
        if (stopped) return false
        val conflict = blocked[path]
        val released = conflict != null && installed.find(conflict) == null
        if (seen[path] == stamp && !released) {
            publish(path)
            return false
        }
        discard(path)
        val stopping = retiring.any { it.mod.source == path.toString() }
        if (stopping) postponed = true
        return !stopping
    }

    private fun launch(path: Path, mod: InstalledMod): Boolean {
        val name = mod.name
        val current = installed.find(name)
        val sameFolder = current?.generation != null && current.source == mod.source
        if (current != null && !sameFolder) {
            blocked[path] = name
            log("[mods] skipped ${path.fileName}: $name is already in use\n")
            return false
        }
        if (retiring.any { it.mod.name == name } || pending.values.any { it.mod.name == name }) {
            seen.remove(path)
            return false
        }
        return boot(path, mod)
    }

    private fun boot(path: Path, mod: InstalledMod): Boolean {
        val name = mod.name
        val previous = roster.values.find { it.mod.generation != null && it.mod.source == mod.source }
        val next = runner.supervisor(mod, roster[name])
        val admitted = when {
            previous != null -> {
                pending[path] = next
                true
            }
            installed.discover(name, mod) -> {
                roster[name] = next
                next.arm()
                catalog.invalidate()
                true
            }
            else -> false
        }
        if (admitted) {
            next.job.invokeOnCompletion { mod.generation?.close() }
            next.job.start()
        } else {
            seen.remove(path)
            next.job.cancel()
        }
        return admitted
    }

    private fun publish(path: Path) {
        val candidate = pending[path]?.takeIf { it.settled.isCompleted } ?: return
        val mod = candidate.mod
        val old = roster.values.find { it.mod.generation != null && it.mod.source == mod.source }
        synchronized(candidate) {
            if (old == null || !candidate.canPublish) {
                discard(path)
                return
            }
            if (!installed.discover(mod.name, mod)) {
                discard(path)
                return
            }
            pending.remove(path)
            synchronized(old) {
                roster[mod.name] = candidate
                candidate.arm()
                if (old.mod.name != mod.name) withdraw(old) else retire(old, "restarted")
            }
        }
    }

    private fun withdraw(old: ModSupervisor) {
        roster.remove(old.mod.name, old)
        installed.discover(old.mod.name, null)
        retire(old, "removed")
        catalog.invalidate()
    }

    private fun retire(old: ModSupervisor, reason: String) {
        retiring.add(old)
        old.retire(reason)
    }

    private fun discard(path: Path) {
        val candidate = pending.remove(path) ?: return
        retiring.add(candidate)
        candidate.stop("restarted")
    }

    fun managed(name: String) {
        val old = roster[name]?.mod
        if (old?.generation != null) changed.add(Path.of(old.source))
        pending.filterValues { it.mod.name == name }.keys.forEach {
            changed.add(it)
            discard(it)
        }
    }

    /** Fences the watch for good and withdraws its packages, which no later look would. Called under the runner lock
     *  its folder is let go in: the packages are found by their folder, so a later watch of it must not have begun. */
    fun release(): List<ModSupervisor> {
        val held = fence()
        roster.values.filter(::ours).forEach(::withdraw)
        return held + retiring
    }

    fun fence(): List<ModSupervisor> {
        stopped = true
        job?.cancel()
        return pending.values + retiring
    }
}
