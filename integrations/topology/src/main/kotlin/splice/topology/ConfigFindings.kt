// NEW: fail-closed boot (design rule: "config findings refuse boot, all listed at once, and the CLI offers an
// interactive fix session; never boot on a finding or fix silently"). Boot used to stop at the FIRST exception
// the loader threw, so a file with three problems took three restarts, each naming only the next one.
//
// Every finding names a key path and a line and NEVER a value: splice.toml legally carries credential-like
// `extra_headers` entries, and a finding reaches the refusal, the daemon log and a fix session alike (the rule
// 7ad358eda set for the structural findings).
package splice.topology

import kotlinx.serialization.SerializationException
import splice.core.capability.CapabilityDeclarations
import splice.core.config.retiredKnobsByKey
import splice.core.mode.FoundModes
import splice.core.mode.ModeSettingsReader
import splice.core.model.HeadDiscoveredModels
import splice.core.topology.Dialect
import splice.core.topology.Topology
import splice.core.topology.TopologyExtensions
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyFindings
import splice.core.topology.TopologyRuleViolation
import splice.core.topology.gateway.ServingBoundMove
import splice.core.topology.mods.ModsConfig
import splice.core.topology.toml.TomlLines
import splice.core.util.SafeFailureText
import splice.core.util.TopologyTypeFailure
import java.nio.file.Path

/** What reading splice.toml for boot produced: the topology, or every reason it cannot serve. */
public sealed class ConfigRead {
    /** [warnings] boot says and serves past (upgrade-compat, Nov 23, 2026): what a 0.6.4 file left on a head that its
     *  provider should hold, and a retired knob splice ignores. Each names a key path and never a value, as a finding
     *  does, and `splice check-config --fix` offers each one's fix. */
    public data class Ready(val topology: Topology, val warnings: List<TopologyFinding> = emptyList()) : ConfigRead()

    /** [findings] is never empty. */
    public data class Refused(val findings: List<TopologyFinding>) : ConfigRead()
}

/** What a local runtime that is up says about the rows a topology declares (v0.4.0 section 10, fail-closed boot): a row
 *  it serves less of, a model it does not list, a model it says cannot call tools. Each refusal is a finding with a key
 *  path ([ModelRowLine] reads its line). The network lives in :app; a reader with no runtime to ask passes nothing. */
public fun interface LocalRowFindings {
    public fun of(topology: Topology): List<TopologyFinding>
}

/** What boot reads beside splice.toml's own text: each retired knob splice's environment or saved settings still set
 *  ([retired], said as warnings: splice ignores them), and the modes splice carries ([modes]: their names, which a
 *  `[modes.<name>]` table must name, and the findings of any that are broken). Null leaves each out. */
public data class BootSettings(val retired: RetiredSettings? = null, val modes: ModeFindings? = null)

/** Resolves the catalog after reading mod declarations, even when other settings prevent a topology decode. */
public fun interface ModeFindings {
    public fun of(mods: ModsConfig, configDir: Path, topology: Topology?, discover: Boolean): FoundModes
}

/** Reads splice.toml text the way boot does and collects EVERY finding instead of throwing the first.
 *
 *  Three layers, in the order a reader meets them: the structural guards ktoml lacks (all of them), then the
 *  decode (one finding: ktoml stops at its first type error, and a half-decoded topology has nothing later to
 *  check), then the checks the decode does not make but the daemon would trip on: an undeclared provider, an auth
 *  kind its provider's dialect cannot carry, a bad or shared port, an override the daemon would ignore. The roster
 *  check is left out: it needs the models a runtime discovers, which boot does not have yet, so it stays a per-head
 *  DEGRADED, never a refusal.
 *
 *  [stateBase] only satisfies the knob check's constructor; nothing here reads state but [retired], which warns of a
 *  retired knob still set in splice's environment or saved in its state folder. Neither refuses boot: splice reads
 *  neither, and the daemon clears a saved one at its start (SavedSettingsPrune). */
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
        // Read the extensions apart so their findings are reported alongside the schema's.
        val parts = TopologyFileParts(source)
        val mods = parts.mods
        val desktop = parts.desktop.read
        val text = parts.rest
        // A structural finding is answered BEFORE any decode: a head roster written as an array of strings sends the
        // decoder into the loop the preflight exists to prevent, so the decoder never sees such a file.
        val structural = TomlStructurePreflight.failures(text).map { finding(it) }
        val decoded = if (structural.isEmpty()) decode(text) else null
        val topology = decoded?.getOrNull()
        val messages = topology?.headsSpeaking(Dialect.ANTHROPIC_PASSTHROUGH)
        val declared = CapabilityDeclarations(topology?.heads?.keys, messages = messages)
            .read(parts.capabilities.tables)
        // A malformed pin may have been omitted from the decoded rows. Never execute its source as a loose JAR.
        val found = beside.modes?.of(mods.config, configDir ?: stateBase, topology, mods.findings.isEmpty())
        // `[modes.<name>] heads.<key>` names a provider (0.7.0), or a head an upgraded file still holds: a switch the
        // console wrote for a head before 0.7.0 keeps working, and never stops the daemon booting after an upgrade.
        val known = topology?.let { it.providers.keys + it.heads.keys }
        val modes = ModeSettingsReader(known, found?.names, served(topology))
            .read(parts.modes.tables)
        val elsewhere = declared.findings + modes.findings + mods.findings + desktop.findings +
            found?.findings.orEmpty()
        if (decoded == null) return refused(structural + TopologyTypeMismatch.all(text) + elsewhere)
        if (topology == null) return refused(undecodable(text, requireNotNull(decoded.exceptionOrNull())) + elsewhere)
        val moves = ServingBoundMove(topology)
        val checks = TopologyFindings.of(
            topology,
            HeadDiscoveredModels { emptyList() },
            stateBase,
            rosters = false,
            configDir = configDir,
        )
            .map { it.copy(message = withFix(it), line = lineOf(text, it.path), move = it.move ?: moves.of(it)) }
        val local = runtimes.of(topology).distinct()
            .map { it.copy(line = rowOrKeyLine(text, it.path)) }
        val extensions = TopologyExtensions(
            capabilities = declared.capabilities,
            modes = modes.settings,
            mods = mods.config,
            desktop = desktop.config,
        )
        val ready = topology.copy(extensions = extensions)
        val warnings = TopologyFindings.warnings(topology)
            .map { it.copy(line = rowOrKeyLine(text, it.path)) } + beside.retired?.warnings(topology).orEmpty()
        return refused(checks + OperatorTelemetryFindings.of(topology) + local + elsewhere, ready, warnings)
    }

    /** The first path segments the server's listener serves its commands at: each `[server] commands` entry, and the
     *  key and the command of every head the listener serves by the same rule (ServerConfig.serves), either of which
     *  reaches that head there; null without a topology. */
    private fun served(topology: Topology?): Set<String>? = topology?.let { read ->
        val heads = read.heads.flatMap { (key, head) ->
            val command = head.claude.command ?: key
            if (read.server.serves(key, command)) listOf(key, command) else emptyList()
        }
        (read.server.commands + heads).toSet()
    }

    /** A knob finding keeps boot's own reason as written (the console writer pins its exact text); the boot
     *  refusal adds what to do about it. A retired knob has no value left to fix, only its line to remove. */
    private fun withFix(finding: TopologyFinding): String = when {
        !finding.path.startsWith("defaults.") && !finding.path.contains(".overrides.") -> finding.message
        finding.path.substringAfterLast('.') in retiredKnobsByKey -> "${finding.message}; remove the line"
        else -> "${finding.message}; fix the value or remove the line"
    }

    /** The decode as a value: its failure is a finding, never a throw out of a read. */
    private fun decode(text: String): Result<Topology> = try {
        Result.success(TopologyLoader.decode(text))
    } catch (broken: IllegalArgumentException) {
        Result.failure(broken)
    } catch (broken: SerializationException) {
        Result.failure(broken)
    }

    /** A file the decode refused: every wrong type and unknown key the schema proves, the line the parser names for a
     *  syntax error, and only when neither says anything a sentence that the text is withheld. */
    private fun undecodable(text: String, broken: Throwable): List<TopologyFinding> {
        val scanned = TopologyTypeMismatch.all(text)
        val syntax = syntaxFinding(broken)
        val rule = ruleFinding(text, broken)
        return when {
            rule != null -> scanned + rule
            syntax != null -> scanned + syntax
            scanned.isNotEmpty() -> scanned
            else -> listOf(TopologyFinding(FINDING_FILE, WITHHELD))
        }
    }

    /** A table's own rule, which the decoder may wrap: its key, splice's sentence, and the first line assigning it. */
    private fun ruleFinding(text: String, broken: Throwable): TopologyFinding? =
        generateSequence(broken) { it.cause }.take(MAX_CAUSES).filterIsInstance<TopologyRuleViolation>().firstOrNull()
            ?.let { rule ->
                val assigns = Regex("(^|[{,\\s])${Regex.escape(rule.key)}\\s*=")
                val line = text.lineSequence().indexOfFirst { assigns.containsMatchIn(it.substringBefore('#')) }
                TopologyFinding(FINDING_FILE, rule.message.orEmpty(), (line + 1).takeIf { line >= 0 })
            }

    /** The parser's own "Line N:" prefix is the only part of its message read, and only its digits: the rest can quote
     *  the value on that line. */
    private fun syntaxFinding(broken: Throwable): TopologyFinding? =
        PARSER_LINE.find(broken.message.orEmpty())?.let { found ->
            TopologyFinding(FINDING_FILE, SYNTAX, found.groupValues[1].toInt())
        }

    private fun refused(
        findings: List<TopologyFinding>,
        topology: Topology? = null,
        warnings: List<TopologyFinding> = emptyList(),
    ): ConfigRead = when {
        findings.isNotEmpty() -> ConfigRead.Refused(findings)
        topology != null -> ConfigRead.Ready(topology, warnings)
        else -> error("a read with neither findings nor a topology")
    }

    /** A failure as a finding. A type failure names its key and line; the others have only their safe sentence, and
     *  a structural one already carries its own line. */
    private fun finding(broken: Throwable): TopologyFinding {
        return if (broken is TopologyTypeFailure) {
            TopologyFinding(broken.key, "expects ${broken.expected.label}: ${broken.fix()}", broken.line)
        } else {
            val said = SafeFailureText.render(broken)
            val at = STRUCTURE_LINE.find(said)?.groupValues?.get(1)?.toInt()
            TopologyFinding(FINDING_FILE, said.replace(STRUCTURE_LINE, ""), at)
        }
    }

    /** The line a finding's key path sits on: its own `key =` line, else its table's header, else nothing. A path
     *  like heads.x.port is table heads.x, key port. A line inside a multi-line string is never either (TomlLines). */
    private fun lineOf(text: String, path: String): Int? = TomlLines(text).of(path.split('.'))

    /** The line of a finding about one model row (`providers.<p>.models[<id>]`, ModelRowLine), else [lineOf]. */
    private fun rowOrKeyLine(text: String, path: String): Int? = rows.of(text, path) ?: lineOf(text, path)

    private val rows = ModelRowLine()
    private const val FINDING_FILE = "splice.toml"
    private const val SYNTAX =
        "the parser cannot read this line; check it for a missing =, quote or bracket, or a value the setting rejects"
    private const val WITHHELD =
        "the file cannot be decoded and the parser's text is withheld because it can quote values; check the last edit"

    // why: a decoder wraps a rule failure at most a few levels deep; the walk stops on a cyclic or runaway chain.
    private const val MAX_CAUSES = 8

    private val PARSER_LINE = Regex("^Line (\\d+):")
    private val STRUCTURE_LINE = Regex(" \\(line (\\d+)\\)")
}
