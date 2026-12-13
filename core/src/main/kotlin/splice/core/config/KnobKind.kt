package splice.core.config

public enum class KnobKind { STRING, NUMBER, BOOL }
public enum class KnobTarget { PROVIDER, HEAD }
public enum class LegacyKnobOwner { CHATGPT, GROK }

/**
 * [provider] and [head] say where a route can set its own value, not what a command inherits.
 * A command edit moves only shared settings to the provider; timing bounds aren't command-editable.
 */
public enum class KnobScope(
    public val provider: Boolean,
    public val head: Boolean,
) {
    GLOBAL(provider = false, head = false),
    PROVIDER_BOUND(provider = true, head = false),
    SHARED(provider = true, head = true),
    ROUTE_LOCAL(provider = true, head = true),
    ROUTE_ONLY(provider = true, head = true),
    ;

    /** Where a command's override belongs, including when clearing a retired or pinned value. */
    internal val commandTarget: KnobTarget?
        get() = when {
            !head -> null
            this == SHARED -> KnobTarget.PROVIDER
            else -> KnobTarget.HEAD
        }
}

// Compatibility indexes used by topology migration, boot findings and the control plane.
public val knobsByKey: Map<String, Knob> = Knob.entries.associateBy { it.key }
public val restartRequiredKnobKeys: List<String> = Knob.entries.filter { it.restartRequired }.map { it.key }
internal val headOnlyKnobKeys: Set<String> = Knob.entries.filter { it.headOnly }.map { it.key }.toSet()
public val daemonWideKnobs: Set<Knob> = Knob.entries.filterTo(LinkedHashSet()) { !it.scope.head }
internal val providerServingKnobs: Set<Knob> =
    Knob.entries.filterTo(LinkedHashSet()) { it.scope == KnobScope.PROVIDER_BOUND }
public val providerCarriedKnobs: Set<Knob> =
    Knob.entries.filterTo(LinkedHashSet()) { it.scope.commandTarget == KnobTarget.PROVIDER }

internal const val DAEMON_WIDE_OVERRIDE: String = "is daemon-wide; set it under [defaults] instead"
