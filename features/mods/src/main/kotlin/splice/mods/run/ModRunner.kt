package splice.mods.run

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.mods.ModProjects
import splice.mods.ModRuntime
import splice.mods.ModRuntimeStatus
import splice.mods.handover.ModAcceptedBatches
import splice.mods.handover.ModHandover
import splice.mods.handover.ModHandoverBatch
import splice.mods.handover.ModHandoverStarts
import splice.mods.install.InstalledMod
import splice.mods.install.InstalledMods
import splice.mods.install.ModFolderSource
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.LifecycleScope
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.util.concurrent.ConcurrentHashMap

// why: a remote install can report starting instead of waiting for a hung load
private const val CHANGE_WAIT_MS = 10_000L
private const val MOD_TEARDOWN_MS = 9000L // why: a blocked mod must not hold the daemon after retirement

public class ModRunner(
    private val paths: StatePaths,
    private val installed: InstalledMods,
    private val log: LogSink,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
    private val waiter: Waiter = ProcessWaiter(),
    /** The trusted project folders whose packages this runner also serves; none where null. */
    projects: ModProjects? = null,
) : ModRuntimeStatus {
    public val events: ModEventHub = ModEventHub()
    private val catalog = ModSurfaceCatalog(installed)
    private val scope = LifecycleScope(io)
    private val roster = ConcurrentHashMap<String, ModSupervisor>()
    private val watches = ModFolderWatches(this, installed, roster, catalog, log)
    private val source = ModFolderSource(paths)
    private val folders = watches.open(source)

    /** The trusted project folders served beside the global one; none where this runner serves no projects. */
    public val projectFolders: ModProjectFolders? = projects?.let { ModProjectFolders(paths, it, watches, log) }
    private val acceptedBatches = ModAcceptedBatches()
    private var handover: ModHandover? = null

    /** The daemon this one has handed its mods to, which answers for them from then on; null before that. */
    @Volatile public var successor: ModSuccessor? = null
        private set

    /** Whether this runner serves mods now: started, and neither handed over nor stopped. */
    public val serving: Boolean @Synchronized get() = run != null && !stopped

    /** Publish the host API, recovery barrier and predecessor together before any watcher can launch a mod. */
    private inner class Run(sessions: ModSessions?, val recovered: Job?, val starts: ModHandoverStarts) {
        val calls = ModCalls(sessions)
        val setup = ModProcessSetup(paths, log, calls, installed.bun, catalog, io)
    }

    @Volatile private var run: Run? = null
    private var stopped = false

    override val handoverDropped: Long get() = events.handoverDropped
    public val revision: Long get() = catalog.revision
    public val rosterChanges: StateFlow<Long> get() = catalog.rosterChanges

    @Synchronized
    public fun surfaces(): List<ModSurface> = roster.values.mapNotNull { it.surface }.sortedBy(ModSurface::name)

    public fun hostRows(): JsonArray = run?.calls?.hostRows() ?: JsonArray(emptyList())

    @Synchronized
    public fun beginHandover(port: Int, key: MgmtKey) {
        // The fence below ends what this daemon accepts, so the list handed on is final.
        val forwarding = ModHandover(scope, port, key, log, acceptedBatches.snapshot())
        handover = forwarding
        successor = ModSuccessor(port, key)
        events.handOver(forwarding)
        fence("handover", forwarding)
    }

    public fun leave(starts: Collection<splice.mods.sessions.ModPendingSession> = emptyList()) {
        handover?.leave(starts)
    }

    @Synchronized
    public fun acceptHandover(batch: ModHandoverBatch): Boolean {
        val active = run ?: return false
        if (stopped || active.starts.holds(batch)) return false
        val sender = batch.sender
        val last = sender?.let(acceptedBatches::of) ?: -1L
        if (sender != null && batch.ordinal <= last) return true
        if (batch.startsComplete) acceptedBatches.record(batch.accepted, batch.acceptedAgeMs)
        batch.events.forEach(::receive)
        events.deliveryLoss.add(batch.droppedAfter(last))
        active.starts.accept(batch)
        if (sender != null) acceptedBatches.record(sender, batch.ordinal)
        return true
    }

    private fun receive(event: splice.mods.handover.ModDelivery) {
        val target = event.only
        when {
            target != null -> roster[target]?.receive(event) ?: events.deliveryLoss.add()
            roster.isEmpty() -> events.deliveryLoss.add()
            else -> roster.values.forEach { it.receive(event) }
        }
    }

    public suspend fun stop(reason: String = "daemon stop") {
        val stopping = fence(reason)
        try {
            withTimeoutOrNull(MOD_TEARDOWN_MS) {
                folders.job?.join()
                projectFolders?.join()
                stopping.map(ModSupervisor::job).joinAll()
            }
        } finally {
            try {
                // A cancelled wait is also a deadline. Take the pipe results before finalizing the relay.
                withContext(NonCancellable) { handover?.finish(stopping.sumOf(ModSupervisor::handoverLoss)) }
            } finally {
                scope.cancel()
            }
        }
    }

    override fun of(name: String): ModRuntime? = roster[name]?.status()

    @Synchronized
    override fun changed(name: String) {
        if (run == null || stopped) return
        val prior = roster[name]
        val mod = installed.find(name)
        folders.managed(name)
        when {
            prior?.mod?.generation != null -> prior.retire("restarted")
            mod == null -> prior?.stop("removed")
            !mod.enabled -> prior?.stop("disabled")
            else -> prior?.stop("restarted")
        }
        catalog.invalidate()
        if (mod?.enabled != true) return
        val next = supervisor(mod, prior)
        roster[name] = next
        next.arm()
        next.job.start()
    }

    @Synchronized
    override fun granted(name: String) {
        roster[name]?.regrant()
    }

    internal fun supervisor(mod: InstalledMod, prior: ModSupervisor?): ModSupervisor {
        val active = checkNotNull(run)
        val replacing = mod.generation != null && prior?.mod?.generation != null
        return ModSupervisor(
            scope,
            if (replacing) active.recovered else prior?.job ?: active.recovered,
            ModBoot(mod, if (replacing) prior.guardian else null),
            active.setup,
            events,
            prior?.output ?: ModOutput(paths, mod.name, log, clock),
            waiter,
        )
    }

    override suspend fun settled(name: String) {
        val supervisor = roster[name] ?: return
        val mod = installed.find(name)
        withTimeoutOrNull(CHANGE_WAIT_MS) {
            if (mod?.enabled == true) supervisor.settled.await() else supervisor.job.join()
        }
        if (mod == null && supervisor.job.isCompleted) roster.remove(name, supervisor)
    }

    /** Arms intake before listeners open. Only the mod jobs wait for the post-bind history and process checks. */
    @Synchronized
    public fun start(
        sessions: ModSessions? = null,
        recoveredSessions: Job? = null,
        handoverStarts: ModHandoverStarts = ModHandoverStarts(false),
    ) {
        if (run != null || stopped) return
        val active = Run(sessions, recoveredSessions, handoverStarts)
        ModLeftCopies(source.generations, active.setup.records, log).clear(scope, recoveredSessions)
        run = active
        installed.runtime = this
        listOfNotNull(installed.rosterWarning, installed.grants.unreadable).forEach { log("[mods] $it\n") }
        installed.all().filter { it.enabled }.forEach { changed(it.name) }
        folders.start(scope)
        projectFolders?.start(scope)
    }

    @Synchronized
    private fun fence(reason: String, forwarding: ModHandover? = null): List<ModSupervisor> {
        stopped = true
        val others = folders.fence() + projectFolders?.fence().orEmpty()
        others.forEach { it.stop(reason) }
        val served = ArrayList(roster.values)
        served.forEach { if (forwarding == null) it.stop(reason) else it.handOver(reason, forwarding) }
        return served + others
    }
}

/** The next daemon as this one reaches it: the control [port] they share, and the management [key]. */
public data class ModSuccessor(public val port: Int, public val key: MgmtKey)
