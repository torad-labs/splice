package splice.core.config

import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/** A published per-head override change invalidates config snapshots, not account or stream state. */
public fun interface ConfigRevisionChanged {
    public operator fun invoke(): Unit
}

/** A provider serves the gateway directly and supplies the layer beneath each of its commands. */
public class HeadOverrideLayer(
    boot: Map<String, Map<String, String>>,
    inherited: Map<String, Map<String, String>> = emptyMap(),
) {
    private val held = AtomicReference(Observation(frozen(boot), frozen(inherited)))
    private var changed = ConfigRevisionChanged {}

    public fun observeChanges(listener: ConfigRevisionChanged) {
        changed = listener
    }

    /** Merge once at publication. Keep ownership alongside values: an override can equal the value it shadows. */
    public class Observation(
        public val own: Map<String, Map<String, String>>,
        public val inherited: Map<String, Map<String, String>>,
    ) {
        public val merged: Map<String, Map<String, String>> = (inherited.keys + own.keys).associateWith { layer ->
            val shared = inherited[layer].orEmpty().filterKeys { knobsByKey[it]?.inherited == true }
            val local = own[layer].orEmpty().filterKeys { refusal(layer, it) == null }
            Collections.unmodifiableMap(shared + local)
        }.let(Collections::unmodifiableMap)

        public fun source(head: String, knob: Knob): KnobSource = when {
            head.startsWith(PROVIDER_LAYER_PREFIX) -> KnobSource.PROVIDER
            knob.scope.head && knob.key in own[head].orEmpty() -> KnobSource.HEAD
            else -> KnobSource.PROVIDER
        }

        /** Unknown settings are diagnosed by the ordinary key lookup. */
        public fun refusal(layer: String, key: String): String? {
            val scope = knobsByKey[key]?.scope ?: return null
            val allowed = if (layer.startsWith(PROVIDER_LAYER_PREFIX)) scope.provider else scope.head
            return DAEMON_WIDE_OVERRIDE.takeUnless { allowed }
        }
    }

    public fun observation(): Observation = held.get()

    /** Every layer as read, including the provider underneath each head. */
    public fun all(): Map<String, Map<String, String>> = observation().merged

    /** Every layer's own knob values, as last read or written, without what it inherits. */
    public fun own(): Map<String, Map<String, String>> = observation().own

    public fun set(head: String, overrides: Map<String, String>) {
        val owned = Collections.unmodifiableMap(LinkedHashMap(overrides))
        held.updateAndGet { now -> Observation(replaced(now.own, head, owned), now.inherited) }
        changed()
    }

    /** Publish a provider and its commands in one revision. A missing layer in the new projection is a reset. */
    public fun publish(
        keys: Set<String>,
        own: Map<String, Map<String, String>>,
        inherited: Map<String, Map<String, String>>,
    ) {
        val local = frozen(own.filterKeys { it in keys })
        val shared = frozen(inherited.filterKeys { it in keys })
        held.updateAndGet { now ->
            Observation(
                Collections.unmodifiableMap(now.own - keys + local),
                Collections.unmodifiableMap(now.inherited - keys + shared),
            )
        }
        changed()
    }

    private fun replaced(
        before: Map<String, Map<String, String>>,
        layer: String,
        values: Map<String, String>,
    ): Map<String, Map<String, String>> =
        Collections.unmodifiableMap(if (values.isEmpty()) before - layer else before + (layer to values))

    private fun frozen(layers: Map<String, Map<String, String>>): Map<String, Map<String, String>> =
        layers.mapValues { (_, values) -> Collections.unmodifiableMap(LinkedHashMap(values)) }
            .let(Collections::unmodifiableMap)
}

/** A provider's own layer shares no key with a command. */
public const val PROVIDER_LAYER_PREFIX: String = "providers."
