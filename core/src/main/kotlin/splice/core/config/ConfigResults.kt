// PORT-OF: server/src/config.mjs configLayers/patchConfig RETURN SHAPES @ pre-public-port-baseline
// — behaviourless DTOs. They hold no invariant of their own; the two that matter are held by their
// producer in ConfigService.kt: [ConfigLayers] must report layeredRaw's precedence ORDER (the
// dashboard's provenance surface reads it as truth, so a divergence makes the panel lie), and
// [PatchResult.effective] is the POST-patch view, read after the runtime layer is applied.
// STAYS IN :core (HD-25, 2026-08-18): the only real consumer is the control-plane dashboard and the
// instinct is to move these to splice.control.api. That destination is CLOSED — the module
// direction law forbids :core depending on :daemon-control (splice.module-law.gradle.kts), and these are
// what :core hands out, not what it reads back.
package splice.core.config

public data class ConfigLayers(
    val defaults: Map<String, Any?>,
    val headOverrides: Map<String, Any?>,
    val file: Map<String, Any?>,
    val env: Map<String, Any?>,
    val runtime: Map<String, Any?>,
    /** Above runtime: provider overrides, then a command's own accepted overrides. */
    val perHead: Map<String, Map<String, Any?>> = emptyMap(),
)

/** Effective values and their layer provenance from the same authoritative observation. */
public data class ConfigSnapshot(
    val effective: SpliceConfig,
    val layers: ConfigLayers,
)

/** Immutable effective values observed at publication. The listener must only enqueue bounded memory work. */
public data class EffectiveConfigObservation(
    val sequence: Long,
    val atMs: Long,
    val global: Map<String, Any?>,
    val heads: Map<String, Map<String, Any?>>,
    /** A collapsed or failed publication cannot certify the intervening interval. */
    val unknownFromMs: Long? = null,
    val headsComplete: Boolean = true,
)

public fun interface EffectiveConfigObserver {
    public fun changed(observation: EffectiveConfigObservation)
}

public data class PatchResult(
    val applied: Map<String, Any?>,
    val rejected: Map<String, String>,
    val restartRequired: List<String>,
    val effective: SpliceConfig,
    /** Why [applied] did not reach config.json, or null when it did or nothing was applied (V4-299). The
     *  runtime layer holds either way; unsaved, it is gone at the next start. */
    val notPersisted: String? = null,
)
