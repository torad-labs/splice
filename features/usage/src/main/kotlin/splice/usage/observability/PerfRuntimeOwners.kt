package splice.usage.observability

import kotlinx.serialization.json.JsonObject
import splice.observability.runtime.PerfRuntimeSource
import java.lang.ref.WeakReference

/** Actual resource instances, including native runtimes opened lazily after startup. */
public class PerfRuntimeOwners {
    private val sources = ArrayList<WeakRuntimeSource>()
    public var overflow: Boolean = false
        private set

    @Synchronized
    public fun add(source: PerfRuntimeSource) {
        sources.removeAll { !it.alive }
        if (sources.any { it.reads(source) }) return
        if (sources.size < MAX_TRACKED_RUNTIME_OWNERS) sources.add(WeakRuntimeSource(source)) else overflow = true
    }

    /** The instances still in use, each behind a handle that a sampler may keep without keeping the instance. */
    @Synchronized
    public fun snapshot(): List<PerfRuntimeSource> = sources.filter { it.alive }
}

private class WeakRuntimeSource(source: PerfRuntimeSource) : PerfRuntimeSource {
    private val source = WeakReference(source)
    val alive: Boolean get() = source.get() != null

    fun reads(other: PerfRuntimeSource): Boolean = source.get() === other

    /** No measurements once the instance is gone; the next snapshot leaves it out. */
    override fun runtime(): JsonObject = source.get()?.runtime() ?: JsonObject(emptyMap())
}

// Retain at most sixty-four weak owner references and expose overflow instead of extending the runtime registry.
private const val MAX_TRACKED_RUNTIME_OWNERS = 64
