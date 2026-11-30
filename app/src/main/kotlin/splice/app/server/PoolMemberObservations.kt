package splice.app.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.app.models.MemberModelPublication
import splice.app.models.MemberModelWatch
import splice.app.models.UpstreamMemberSnapshot
import splice.app.models.UpstreamModelProbe
import splice.app.models.UpstreamModelSnapshot
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamPool
import splice.core.pool.UpstreamReadyEpoch
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.models.list.ListedModel
import splice.models.list.ModelList
import splice.upstream.Ticker
import splice.upstream.readiness.ReadinessReading

/** Owns the watches that produce a pool's health and model evidence; publishes it without copying a roster. */
internal class PoolMemberObservations(
    private val scope: CoroutineScope,
    private val healthDispatcher: CoroutineDispatcher,
    private val healthTicker: Ticker,
    private val modelDispatcher: CoroutineDispatcher,
    private val modelTicker: Ticker,
) {
    private val revision = MutableStateFlow(0L)

    /** A coalescing notice to reread the pool's evidence, not a stream of rosters. */
    val changes = revision.asStateFlow()

    /** Directory-backed providers publish model changes even when a pool's current membership is empty. */
    @Volatile
    private var directoryProviders = emptySet<String>()

    fun configureDirectoryProviders(keys: Set<String>) {
        directoryProviders = keys.toSet()
    }

    fun isDirectoryBacked(key: String): Boolean = key in directoryProviders

    private fun changed() {
        revision.update { it + 1 }
    }

    inner class Watched(
        val pool: UpstreamPool,
        private val check: PoolCheck,
        private val probe: UpstreamModelProbe?,
    ) {
        // The pool monitor guards both the members and their checked-ready epochs.
        private val members = HashMap<UpstreamIdentity, MemberWatch>()

        private val publishesChanges: Boolean get() = isDirectoryBacked(pool.provider)

        fun reconcile() = synchronized(pool) {
            val active = pool.probeStates.map { it.identity }
            (members.keys - active.toSet()).forEach { members.remove(it)?.cancel() }
            active.filterNot(members::containsKey).forEach { identity ->
                val models = probe?.let {
                    MemberModelWatch(scope, modelDispatcher, identity, it, modelTicker, Publication(identity))
                }
                val health = watchHealth(identity, waitFirst = false)
                members[identity] = MemberWatch(health, models)
                models?.start()
                health.start()
            }
        }

        /** One immediate check (or one interval later after a crash), then one every interval until stopped. */
        private fun watchHealth(upstream: UpstreamIdentity, waitFirst: Boolean): Job {
            val everyMs = check.everyMs
            val loop = scope.launch(healthDispatcher, start = CoroutineStart.LAZY) {
                if (waitFirst && !healthTicker.awaitTick(everyMs)) return@launch
                while (isActive) {
                    ask(upstream)
                    if (!healthTicker.awaitTick(everyMs)) return@launch
                }
            }
            loop.invokeOnCompletion { cause ->
                if (cause == null || cause is CancellationException) return@invokeOnCompletion
                val why = "its health check stopped (${SafeFailureText.render(cause)})"
                pool.checked(upstream, healthy = false, said = why)
                if (scope.isActive) restartHealth(upstream, loop)
            }
            return loop
        }

        private fun restartHealth(upstream: UpstreamIdentity, died: Job) {
            synchronized(pool) {
                val member = members[upstream] ?: return
                if (member.health !== died) return
                val health = watchHealth(upstream, waitFirst = true)
                member.health = health
                health.start()
            }
        }

        private suspend fun ask(upstream: UpstreamIdentity) {
            val reading = Cancellables.runCatchingCancellable { check.ask(upstream.config) }.fold(
                onSuccess = { it },
                onFailure = { ReadinessReading(false, "the check failed: ${SafeFailureText.render(it)}") },
            )
            pool.checked(upstream, reading.ready, reading.said)
        }

        fun snapshot(): UpstreamModelSnapshot = synchronized(pool) {
            val observed = pool.probeStates.map { state ->
                val models = members[state.identity]?.models?.current(state.readyEpoch)
                UpstreamMemberSnapshot(state, models)
            }
            UpstreamModelSnapshot(observed)
        }

        fun membershipChanged() {
            if (publishesChanges) changed()
        }

        private inner class Publication(private val identity: UpstreamIdentity) : MemberModelPublication {
            override fun roster(epoch: UpstreamReadyEpoch, models: List<ListedModel>) {
                val visibleChange = synchronized(pool) {
                    val member = members[identity] ?: return
                    // A health check or a refused lease can end an epoch while a sample is in flight.
                    if (!identity.isReady(epoch)) return
                    val before = if (publishesChanges) usableRows() else null
                    checkNotNull(member.models).record(epoch, models)
                    before != null && before != usableRows()
                }
                if (visibleChange) changed()
            }

            override fun epochInvalidated() {
                // Directory changes already announce retirement; only a retained member can lose readiness.
                if (publishesChanges && pool.probeStates.any { it.identity === identity }) changed()
            }
        }

        // Compare the actual ordered union: an earlier row can shadow another member's row of the same ID.
        private fun usableRows() = ModelList.discoveryModels(snapshot().models)
    }

    private class MemberWatch(var health: Job, val models: MemberModelWatch?) {
        fun cancel() {
            health.cancel()
            models?.cancel()
        }
    }
}
