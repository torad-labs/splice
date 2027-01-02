package splice.mods.run

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.mods.ModDiagnostics
import splice.mods.ModLoadFacts
import splice.mods.ModRuntime
import splice.mods.ModRuntimeState
import splice.mods.events.TAGGED_REQUEST
import splice.mods.handover.ModDelivery
import splice.mods.handover.ModHandover
import splice.mods.handover.ModHandoverEvents
import splice.mods.install.HashVerdict
import splice.mods.install.InstalledMod
import splice.mods.install.ModBunRuntime
import splice.upstream.Waiter
import java.nio.file.Path

// why: watch a retiring owner without holding the launch lock or polling the process table at full speed.
private const val OWNER_RECHECK_MS = 1000L

internal class ModSupervisor(
    scope: CoroutineScope,
    prior: Job?,
    private var boot: ModBoot,
    private val setup: ModProcessSetup,
    private val hub: ModEventHub,
    val output: ModOutput,
    private val waiter: Waiter,
) : ModProcessObserver {
    val mod: InstalledMod = boot.mod

    @Volatile private var published = false
    private var retiring = false
    private var prepared: ModLoad.Ready? = null
    val canPublish: Boolean get() = prepared != null && !shutdown.isCompleted
    val guardian: ModIdentity? get() = process?.guardian
    private val shutdown = CompletableDeferred<String>()
    private val crashes = ModCrashes(output.clock)
    private var intake = newPipe()
    val settled = CompletableDeferred<Unit>()
    val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            if (prior != null && mod.generation != null) {
                select<Unit> {
                    prior.onJoin { }
                    shutdown.onAwait { }
                }
            } else {
                prior?.join()
            }
            if (!shutdown.isCompleted) runMod()
        } finally {
            settled.complete(Unit)
        }
    }

    @Volatile private var current = ModRuntime(ModRuntimeState.STARTING)

    @Volatile private var process: ModProcess? = null

    @Volatile private var lastError: String? = null

    @Volatile private var bunPath: Path? = null

    // A slow observer may itself be waiting for an action. Only retiring the request pipe withdraws tools.
    val surface: ModSurface? get() = process?.pipe?.requests?.surface

    fun status(): ModRuntime {
        val now = current
        val live = process
        val byEvent = output.drops.byEvent()
        val transport = output.drops.transportCount()
        val dropped = byEvent.values.sum()
        val stuck = live?.pipe?.stuck == true
        return now.copy(
            state = if (now.state == ModRuntimeState.RUNNING && stuck) ModRuntimeState.STUCK else now.state,
            why = if (stuck) "not reading its events (stuck 30 s, $dropped dropped)" else now.why,
            dropped = dropped,
            diagnostics = ModDiagnostics(
                byEvent,
                transport,
                output.drops.logCount(),
                crashes.restartsInWindow(),
                live?.lastError ?: lastError,
                bunPath?.toString(),
            ),
        )
    }

    @Synchronized
    fun arm() {
        published = true
        val loaded = prepared
        if (loaded == null) {
            hub.bind(ModListener(mod.name, intake), ModHandoverEvents.names)
        } else {
            val wall = setup.catalog.wall(mod)
            val watched = (loaded.observing ?: loaded.events).intersect(ModHandoverEvents.names + TAGGED_REQUEST)
            val observers = wall.watched(watched)
            intake.loaded(observers)
            hub.bind(ModListener(mod.name, intake), observers)
            intake.requests.ready(wall.answered(loaded))
        }
    }

    /** The mod was granted a capability: what it opens reaches the process that runs now. */
    @Synchronized
    fun regrant() {
        if (retiring || shutdown.isCompleted) return
        if (published && prepared != null) arm()
    }

    @Synchronized
    fun retire(reason: String) {
        retiring = true
        hub.unbind(ModListener(mod.name, intake))
        intake.requests.drain().invokeOnCompletion { stop(reason) }
    }

    @Synchronized
    fun receive(delivery: ModDelivery) {
        if (delivery.only != null && delivery.only != mod.name) return
        if (delivery.offAll || mod.name in delivery.offNames) return
        intake.offer(delivery.copy(only = mod.name, received = true))
    }

    /** The next daemon's copy takes over: no request reaches this one any more, and it stops once it has answered
     *  those it has. A call it already runs is not cut, and never runs twice. */
    @Synchronized
    fun handOver(reason: String, forwarding: ModHandover) {
        hub.unbind(ModListener(mod.name, intake))
        intake.handOver(forwarding)
        retire(reason)
    }

    @Synchronized
    fun stop(reason: String) {
        shutdown.complete(reason)
        hub.unbind(ModListener(mod.name, intake))
        intake.finish(reason)
        if (process == null) intake.close()
    }

    @get:Synchronized
    val handoverLoss: Long get() = intake.handoverLoss()

    @Synchronized
    override fun ready(process: ModProcess, loaded: ModLoad.Ready) {
        if (shutdown.isCompleted || retiring) return
        val wall = setup.catalog.wall(mod)
        val uses = wall.uses(loaded, mod.manifest)
        current = ModRuntime(
            ModRuntimeState.RUNNING,
            pid = process.pid,
            loaded = ModLoadFacts(loaded.notice, loaded.events, loaded.refused, loaded.declared, loaded.version, uses),
        )
        wall.missing(mod.name, uses).forEach { output.log.write(it.line()) }
        prepared = loaded
        if (published) arm()
        settled.complete(Unit)
    }

    @Synchronized
    override fun disconnected(process: ModProcess) {
        prepared = null
        process.pipe.requests.close()
        hub.unbind(ModListener(mod.name, process.pipe))
    }

    private suspend fun runMod() {
        Cancellables.runCatchingBestEffort {
            while (!shutdown.isCompleted && attempt()) {
                // Next attempt is paced by the crash policy.
            }
        }.onFailure {
            fail("could not run Bun: ${SafeFailureText.render(it)}")
        }
        settled.complete(Unit)
    }

    private suspend fun attempt(): Boolean {
        val runtime = runtime() ?: return false
        bunPath = runtime.executable
        val child = try {
            setup.launch(boot, runtime, output, intake, shutdown) ?: return false
        } catch (busy: ModStillRunning) {
            return followOwner(busy)
        }
        return runChild(child)
    }

    private suspend fun runChild(child: ModProcess): Boolean {
        boot = ModBoot(mod, null)
        if (current.state == ModRuntimeState.RESTARTING) crashes.restarted()
        process = child
        val exit = child.run(shutdown, this)
        lastError = child.lastError ?: lastError
        process = null
        return when (exit) {
            is ModExit.Failed -> fail("could not load: ${exit.why}")
            is ModExit.Incomplete -> fail(exit.why, exit.group)
            ModExit.Crashed -> restart(child.exitReason())
            ModExit.Stopped -> false
        }
    }

    // A saved group is evidence of ownership, never permission to signal it. Every attempt rechecks
    // the bundle and the current owner under the start lock. Stopping this supervisor cancels the wait.
    private suspend fun followOwner(busy: ModStillRunning): Boolean {
        val message = "${busy.explanation}. Waiting to start automatically. Disable this mod to cancel."
        if (current.why != message) {
            current = ModRuntime(ModRuntimeState.STARTING, why = message)
            output.log.write(message)
        }
        // A staged folder replacement must stay pending until it can actually take over.
        if (published) settled.complete(Unit)
        return pauseBeforeAttempt(OWNER_RECHECK_MS)
    }

    @Synchronized
    private fun rearm() {
        if (shutdown.isCompleted || retiring) return
        intake = newPipe()
        arm()
    }

    private fun newPipe() = ModPipe(output.drops, output.log, output.clock, hub.deliveryLoss, mod, setup.catalog)

    private fun runtime(): ModBunRuntime? {
        val verdict = mod.verify()
        if (verdict is HashVerdict.Refused) {
            fail(verdict.why)
            return null
        }
        return setup.bun.runtimeFor(mod.bunPath).also {
            if (it == null) fail(setup.bun.missing(mod.name))
        }
    }

    private suspend fun restart(why: String): Boolean {
        if (!published) return fail("exited during replacement ($why)")
        val delayMs = crashes.record() ?: return fail("exited 4 times in 10 minutes (last: $why)")
        val message = "exited unexpectedly ($why); restarting in ${delayMs / 1000} s. Events sent to it may be lost."
        current = current.copy(state = ModRuntimeState.RESTARTING, why = message, pid = null)
        output.log.write(message)
        settled.complete(Unit)
        return pauseBeforeAttempt(delayMs).also { if (it) rearm() }
    }

    private suspend fun pauseBeforeAttempt(delayMs: Long): Boolean = coroutineScope {
        val pause = async { waiter.wait(delayMs) }
        try {
            select {
                shutdown.onAwait { false }
                pause.onAwait { true }
            }
        } finally {
            pause.cancel()
        }
    }

    private fun fail(why: String, group: Long? = null): Boolean {
        val message = "Mod ${mod.name}: $why"
        synchronized(this) {
            hub.unbind(ModListener(mod.name, intake))
            intake.close()
            current = current.copy(state = ModRuntimeState.FAILED, why = message, pid = group)
            if (published) setup.catalog.invalidate()
        }
        output.log.write(message)
        return false
    }
}
