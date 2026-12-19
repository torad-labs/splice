package splice.storage.config

import splice.core.config.ConfigLayers
import splice.core.config.ConfigSnapshot
import splice.core.config.ConfigSnapshotGeneration
import splice.core.config.ConfigSnapshotSizes
import splice.core.config.FreshConfig
import splice.core.config.HeadOverrideLayer
import splice.core.config.Knob
import splice.core.config.KnobValues
import splice.core.config.SpliceConfig
import splice.core.memory.HeapCategory
import splice.core.memory.HeapObservation
import splice.core.memory.HeapOwnerState
import splice.core.memory.HeapOwners
import splice.core.memory.HeapRelease
import splice.core.memory.HeapReservations
import splice.core.util.EnvReader
import java.util.Collections

/** Keep one observed generation. Each view is resolved from that generation's immutable layers. */
internal class ConfigSnapshotCache {
    fun interface HeadRead {
        operator fun invoke(head: String?): SpliceConfig
    }

    class View(
        private val inputs: Inputs,
        private val layers: ConfigLayers,
        private val read: HeadRead,
    ) {
        operator fun invoke(head: String?): ConfigSnapshot {
            // A held config must not capture this builder and retain every sibling head's old layers.
            val reader = read
            return ConfigSnapshot(
                SpliceConfig(
                    KnobValues(
                        layers,
                        head,
                        inputs.testIdleFloor,
                        inputs.environment.names,
                    ) { layer, knob -> inputs.overrides.source(layer, knob) },
                    FreshConfig { reader(head) },
                ),
                layers,
            )
        }
    }

    data class Environment(val values: Map<String, String>, val names: Map<String, String>)

    data class Inputs(
        val file: Map<String, Any?>,
        val environment: Environment,
        val runtime: Map<String, Any?>,
        val overrides: HeadOverrideLayer.Observation,
        val testIdleFloor: Boolean,
    ) {
        val env: Map<String, String> get() = environment.values
        val heads: Map<String, Map<String, String>> get() = overrides.merged
    }

    data class Generation(
        val inputs: Inputs,
        val global: ConfigSnapshot,
        val heads: Map<String, ConfigSnapshot>,
        val envRejected: Map<String, String>,
    ) {
        private val estimatedRetainedBytes = ConfigSnapshotSizes.generation(
            ConfigSnapshotGeneration(
                inputs.file,
                inputs.env,
                inputs.environment.names,
                inputs.runtime,
                inputs.heads,
                envRejected,
            ),
        )
        private val layersBytes = ConfigSnapshotSizes.layers(global.layers)
        private var observations: List<HeapObservation> = emptyList()

        // Called only under the cache lock, at binding/publication, never by snapshot accessors.
        fun observe(heap: HeapReservations) {
            if (observations.isNotEmpty()) return
            observations = buildList {
                add(observeOwner(this@Generation, heap, estimatedRetainedBytes))
                add(observeOwner(global.layers, heap, layersBytes))
                add(global.effective.observeHeap(heap).share())
                heads.values.forEach { add(it.effective.observeHeap(heap).share()) }
            }
        }

        private fun <O : Any> observeOwner(owner: O, heap: HeapReservations, bytes: Long): HeapObservation =
            HeapOwners.observe(
                owner,
                heap,
                bytes,
                HeapCategory.CONFIG_SNAPSHOT,
                HeapOwnerState.AWAITING_COLLECTION,
            ).share()

        fun retire(reason: HeapRelease) {
            // Only the cache handles close. Escaped owners keep their separate Cleaner-bound handles.
            observations.forEach {
                it.ownerFinished()
                it.close(reason)
            }
        }

        fun snapshot(head: String?, fresh: FreshConfig): ConfigSnapshot = when {
            head == null -> global
            head in heads -> checkNotNull(heads[head])
            else -> ConfigSnapshot(global.effective.following(fresh), global.layers)
        }
    }

    private val lock = Any()
    private var observation = 0L
    private var held: Generation? = null
    private var heap: HeapReservations? = null

    fun observeSnapshots(source: HeapReservations) {
        synchronized(lock) {
            check(heap == null || heap === source) { "Config snapshot observation source is already bound" }
            heap = source
            held?.observe(source)
        }
    }

    /** Capture alias precedence on every read, without re-coercing an unchanged layer. */
    fun environment(reader: EnvReader): Environment {
        val data = LinkedHashMap<String, String>()
        val names = LinkedHashMap<String, String>()
        for (knob in Knob.entries) {
            val selected = knob.envNames.firstNotNullOfOrNull { name ->
                reader(name)?.takeIf { it.isNotEmpty() }?.let { name to it }
            } ?: continue
            names[knob.key] = selected.first
            data[knob.key] = selected.second
        }
        return Environment(Collections.unmodifiableMap(data), Collections.unmodifiableMap(names))
    }

    /** A newer read or mutation prevents this read from publishing over it. */
    fun begin(): Long = synchronized(lock) { ++observation }

    fun current(): Generation? = synchronized(lock) { held }

    fun publish(ticket: Long, generation: Generation): Generation = synchronized(lock) {
        val source = heap
        if (source != null) generation.observe(source)
        if (ticket == observation) {
            held?.retire(HeapRelease.EVICTED)
            held = generation
        } else {
            // A stale observation can still escape to its reader, but never becomes the held owner.
            generation.retire(HeapRelease.CLOSED)
        }
        generation
    }

    fun invalidate() {
        synchronized(lock) {
            observation++
            held?.retire(HeapRelease.EVICTED)
            held = null
        }
    }
}
