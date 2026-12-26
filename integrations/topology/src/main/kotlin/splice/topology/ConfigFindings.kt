// NEW: every finding of a splice.toml at once. Reading it used to stop at the FIRST exception the loader threw, so a
// file with three problems took three restarts, each naming only the next one. 0.8.0: a start leaves out the part a
// finding names and runs the rest (StartConfig); this strict read is for what must hold every line it is given, such as
// a provider definition `splice add provider` is handed, and for the session that fixes the file.
//
// Every finding names a key path and a line and NEVER a value: splice.toml legally carries credential-like
// `extra_headers` entries, and a finding reaches the refusal, the daemon log and a fix session alike (the rule
// 7ad358eda set for the structural findings).
package splice.topology

import splice.core.mode.FoundModes
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.mods.ModsConfig
import java.nio.file.Path

/** What reading splice.toml whole produced: the topology, or every finding in it. */
public sealed class ConfigRead {
    /** [warnings] a start says and serves past (upgrade-compat, Nov 23, 2026): what a 0.6.4 file left on a head that
     *  its provider should hold, and a retired knob splice ignores. Each names a key path and never a value, as a
     *  finding does, and `splice check-config --fix` offers each one's fix. */
    public data class Ready(val topology: Topology, val warnings: List<TopologyFinding> = emptyList()) : ConfigRead()

    /** [findings] is never empty. */
    public data class Refused(val findings: List<TopologyFinding>) : ConfigRead()
}

/** What a local runtime that is up says about the rows a topology declares: a row it serves less of, a model it does
 *  not list, or a capability mismatch. Reported as boot warnings — never boot refusals — because a transient local
 *  runtime's current load or `--max-model-len` must never stop the daemon from starting. */
public fun interface LocalRowFindings {
    public fun of(topology: Topology): List<TopologyFinding>
}

/** What boot reads beside splice.toml's own text: each retired knob splice's environment or saved settings still set
 *  ([retired], said as warnings: splice ignores them), and the modes splice carries ([modes]: their names, which a
 *  `[modes.<name>]` table must name, and the findings of any that are broken). Null leaves each out. */
public data class BootSettings(val retired: RetiredSettings? = null, val modes: ModeFindings? = null)

/** Resolves the catalog after reading mod declarations, even when other settings prevent a topology decode. */
public fun interface ModeFindings {
    public fun of(mods: ModsConfig, configDir: Path, topology: Topology?): FoundModes
}

/** Reads the whole of a splice.toml text and collects EVERY finding instead of throwing the first.
 *
 *  Three layers, in the order a reader meets them: the structural guards ktoml lacks and the decode ([ConfigSchema]),
 *  then the checks the decode does not make but the daemon would trip on ([ConfigChecks]), then the tables read apart
 *  ([ConfigExtensions]), whose findings are listed whatever the schema says.
 *
 *  [stateBase] only satisfies the knob check's constructor; nothing here reads state but [BootSettings.retired], which
 *  warns of a retired knob still set in splice's environment or saved in its state folder. */
public object ConfigFindings {
    /** [configDir] is the topology's directory, so a head's relative `system_prompt_file` is read where the daemon
     *  reads it; null leaves the prompt check out. [runtimes] adds what each local runtime that is up refuses. */
    public fun read(
        source: String,
        stateBase: Path,
        configDir: Path? = null,
        runtimes: LocalRowFindings = LocalRowFindings { emptyList() },
        beside: BootSettings = BootSettings(),
    ): ConfigRead {
        val parts = TopologyFileParts(source)
        val schema = ConfigSchema(source).read()
        val topology = schema.topology
        val found = beside.modes?.of(parts.mods.config, configDir ?: stateBase, topology)
        val apart = ConfigExtensions(parts, topology, found)
        val checks = ConfigChecks(source, stateBase, configDir)
        val findings = schema.findings + topology?.let { checks.own(it) + checks.conflicts(it) }.orEmpty() +
            apart.findings
        return if (topology == null || findings.isNotEmpty()) {
            ConfigRead.Refused(findings)
        } else {
            ConfigRead.Ready(apart.attached(topology), checks.warnings(topology, runtimes, beside.retired))
        }
    }
}
