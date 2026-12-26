// NEW: 0.8.0. The tables of splice.toml read apart from its schema, `[capabilities.*]`, `[modes.*]` and the mods,
// against the topology they name providers and heads of: what they set, every finding in them, and what goes off for
// one.
package splice.topology

import splice.core.capability.CapabilityDeclarations
import splice.core.mode.FoundModes
import splice.core.mode.ModeSettingsReader
import splice.core.topology.Dialect
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding

/** [topology] null leaves out every check against its providers and heads: a file that did not decode has none. [found]
 *  is the modes splice carries, null where nobody asked for them. */
internal class ConfigExtensions(
    private val parts: TopologyFileParts,
    private val topology: Topology?,
    private val found: FoundModes?,
) {
    // A head or provider that is off is still one splice.toml declares, so a table that names it is not wrong.
    private val offHeads = topology?.offHeads.orEmpty().map { it.part.removePrefix("heads.") }.toSet()
    private val offProviders = topology?.offProviders.orEmpty().keys
    private val capabilities = CapabilityDeclarations(
        topology?.let { it.heads.keys + offHeads },
        messages = topology?.let { it.headsSpeaking(Dialect.ANTHROPIC_PASSTHROUGH) + offHeads },
    ).read(parts.capabilities.tables)

    // `[modes.<name>] heads.<key>` names a provider (0.7.0), or a head an upgraded file still holds: a switch the
    // console wrote for a head before 0.7.0 keeps working.
    private val modes = ModeSettingsReader(
        topology?.let { it.providers.keys + it.heads.keys + offHeads + offProviders },
        found?.names,
        topology?.let(::served),
    ).read(parts.modes.tables)

    val findings: List<TopologyFinding>
        get() = capabilities.findings + modes.findings + parts.mods.findings + found?.findings.orEmpty()

    /** [topology] with what these tables set. */
    fun attached(topology: Topology): Topology = topology.copy(
        extensions = topology.extensions.copy(
            capabilities = capabilities.capabilities,
            modes = modes.settings,
            mods = parts.mods.config,
        ),
    )

    /** What goes off for each finding: a capability, a mode or a mod, or one line of theirs. [config] is the whole
     *  file. */
    fun switchedOff(config: ConfigParts): List<SwitchedOff> = findings.map { finding ->
        val origin = finding.origin
        when {
            origin is TopologyFinding.Origin.Mode ->
                SwitchedOff("modes.${origin.name}", finding.message, label = "mode ${origin.name}")
            finding.inert -> config.partOf(finding)?.takeIf { it.setting } ?: line(finding)
            finding.path.startsWith("mods") -> mod(finding)
            else -> table(finding, config)
        }
    }

    private fun table(finding: TopologyFinding, config: ConfigParts): SwitchedOff {
        val part = checkNotNull(config.partOf(finding)) { "${finding.path} is not in the file it was found in" }
        val mode = part.part.removePrefix("modes.")
        return if (mode == part.part) part else part.copy(label = "mode $mode")
    }

    /** One archive's entry, called by its mod's name where it has one, or a line of `[mods]` itself. */
    private fun mod(finding: TopologyFinding): SwitchedOff {
        val (row, index, key) = JAR_ROW.find(finding.path)?.destructured ?: return line(finding)
        val name = parts.mods.names[index.toInt()]
        val named = key.isEmpty() || finding.message.startsWith("its ")
        return SwitchedOff(
            part = row,
            reason = if (named) finding.message else "$key: ${finding.message}",
            line = finding.line,
            label = name?.let { "mod $it" } ?: row,
        )
    }

    private fun line(finding: TopologyFinding) =
        SwitchedOff(finding.path, finding.message, finding.line, setting = true)

    /** The first path segments the server's listener serves its commands at: each `[server] commands` entry, and the
     *  key and the command of every head the listener serves by the same rule (ServerConfig.serves), either of which
     *  reaches that head there. */
    private fun served(read: Topology): Set<String> {
        val heads = read.heads.flatMap { (key, head) ->
            val command = head.claude.command ?: key
            if (read.server.serves(key, command)) listOf(key, command) else emptyList()
        }
        return (read.server.commands + heads).toSet()
    }
}

private val JAR_ROW = Regex("""^(mods\.jar\[(\d+)])\.?(.*)$""")
