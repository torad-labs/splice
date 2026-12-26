package splice.core.config

import splice.core.memory.HeapWeights
import java.util.Collections

/** The winning layer, even when it deliberately sets a knob to its default. */
public enum class KnobSource { DEFAULT, TOML, FILE, ENV, RUNTIME, PROVIDER, HEAD }

internal sealed class KnobSetting {
    abstract val value: Any?
    abstract val source: KnobSource

    data class Count(override val value: Long?, override val source: KnobSource) : KnobSetting()
    data class Text(override val value: String?, override val source: KnobSource) : KnobSetting()
    data class Flag(override val value: Boolean, override val source: KnobSource) : KnobSetting()
}

/** The layer source of one head's override of a knob. */
public fun interface KnobOverrideSource {
    public operator fun invoke(layer: String, knob: Knob): KnobSource
}

/** A snapshot owns typed values and their sources, not references to other commands' layers. */
public class KnobValues(
    layers: ConfigLayers,
    head: String?,
    private val testIdleFloor: Boolean,
    private val envNames: Map<String, String>,
    private val overrideSource: KnobOverrideSource,
) {
    private val settings: Array<KnobSetting>
    public val scalars: Map<String, Any?>

    init {
        val overrides = head?.let(layers.perHead::get).orEmpty()
        settings = Array(Knob.entries.size) { index ->
            val knob = Knob.entries[index]
            val key = knob.key
            // One precedence decision supplies the value, the API's provenance and "explicitly set" semantics.
            when {
                head != null && key in overrides -> setting(knob, overrides, overrideSource(head, knob))
                key in layers.runtime -> setting(knob, layers.runtime, KnobSource.RUNTIME)
                key in layers.env -> setting(knob, layers.env, KnobSource.ENV)
                key in layers.file -> setting(knob, layers.file, KnobSource.FILE)
                key in layers.headOverrides -> setting(knob, layers.headOverrides, KnobSource.TOML)
                else -> setting(knob, layers.defaults, KnobSource.DEFAULT)
            }
        }
        normalizeHeapBudget()
        scalars = Collections.unmodifiableMap(Knob.entries.associate { it.key to settings[it.ordinal].value })
    }

    private fun setting(knob: Knob, layer: Map<String, Any?>, source: KnobSource): KnobSetting =
        knob.rule.effective(knob, layer, source, testIdleFloor)

    // A non-auto heap budget has to accommodate at least one request at the selected byte cap.
    private fun normalizeHeapBudget() {
        val knob = Knob.MATERIALIZATION_HEAP_BYTES
        val budget = checkNotNull(count(knob))
        if (budget > 0L) {
            val request = HeapWeights.request(checkNotNull(count(Knob.MAX_REQUEST_BYTES)))
            settings[knob.ordinal] = KnobSetting.Count(maxOf(budget, request), source(knob))
        }
    }

    public fun source(knob: Knob): KnobSource = settings[knob.ordinal].source
    public fun envName(knob: Knob): String? = envNames[knob.key].takeIf { source(knob) == KnobSource.ENV }
    public fun minimum(knob: Knob): Long? = (knob.rule as? CountRule)?.minimum(testIdleFloor)
    public fun count(knob: Knob): Long? = checkNotNull(settings[knob.ordinal] as? KnobSetting.Count).value
    public fun text(knob: Knob): String? = checkNotNull(settings[knob.ordinal] as? KnobSetting.Text).value
    public fun flag(knob: Knob): Boolean = checkNotNull(settings[knob.ordinal] as? KnobSetting.Flag).value
}
