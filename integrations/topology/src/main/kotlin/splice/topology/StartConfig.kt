// NEW: 0.8.0 (a start leaves out only what is broken). One bad line in splice.toml used to keep every provider down
// until a person fixed it. A start now leaves out the part each finding names, says so (Topology.off) and runs the
// rest. The broken part is really absent from the topology, so nothing contacts it, lists its models or sends it a key.
// splice.toml is never written. What still stops a start: a file no line of which can be trusted, and the port or
// folder Splice is found by.
package splice.topology

import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import java.nio.file.Path

/** What a start makes of splice.toml. */
public sealed class StartRead {
    /** [topology] is what the daemon runs, without the parts its `off` names. [declared] is what the file declares, for
     *  the writer and the live re-reads to compare a later edit with. [warnings] are said and served past. */
    public data class Serves(
        val topology: Topology,
        val declared: Topology,
        val warnings: List<TopologyFinding>,
    ) : StartRead()

    /** Nothing can start on this file. [findings] is every one met, not only the one that stops the start. */
    public data class Refused(val findings: List<TopologyFinding>) : StartRead()
}

public class StartConfig(
    /** splice.toml's folder, which its relative paths are under. */
    private val configDir: Path,
    private val runtimes: LocalRowFindings = LocalRowFindings { emptyList() },
    private val beside: BootSettings = BootSettings(),
) {
    public fun read(text: String): StartRead {
        val reading = ConfigReading(text)
        val declared = reading.declared()
        val checks = ConfigChecks(text, configDir, configDir)
        val serving = declared?.let { serving(it, reading, checks) }
        val parts = TopologyFileParts(text)
        return if (declared == null || serving == null) {
            val apart = ConfigExtensions(parts, topology = null, found = null)
            StartRead.Refused((reading.findings + apart.findings).distinct())
        } else {
            val found = beside.modes?.of(parts.mods.config, configDir, serving)
            val apart = ConfigExtensions(parts, serving, found)
            val whole = reading.withOff(apart.attached(serving), apart)
            StartRead.Serves(
                HeldBack(whole).topology(),
                declared,
                checks.warnings(serving, runtimes, beside.retired),
            )
        }
    }

    /** [declared] without each part a check refuses, or null when a finding stops the start. What is wrong with a part
     *  by itself goes first, so nothing goes off over a clash with a part that goes off too. */
    private fun serving(declared: Topology, reading: ConfigReading, checks: ConfigChecks): Topology? {
        var topology: Topology? = declared
        while (topology != null) {
            val found = checks.own(topology).ifEmpty { checks.conflicts(topology) }
            if (found.isEmpty()) return topology
            topology = if (reading.leaveOut(found)) reading.decoded() else null
        }
        return null
    }
}

/** splice.toml as far as one read got: the text that is left, what went off, and every finding met. */
internal class ConfigReading(private val source: String) {
    private var text = source
    private val off = LinkedHashMap<String, SwitchedOff>()
    val findings = mutableListOf<TopologyFinding>()

    /** What the file declares: whatever decodes, with what does not left out and named. Only the text decides, so two
     *  reads of one file agree; null when the text cannot be read as a file. */
    fun declared(): Topology? = decoded()?.let { topology ->
        val apart = ConfigExtensions(TopologyFileParts(source), topology, found = null)
        withOff(apart.attached(topology), apart)
    }

    /** What is left of the file, decoded, leaving out each part that does not. */
    fun decoded(): Topology? {
        var read = ConfigSchema(text).read()
        while (read.topology == null && leaveOut(read.findings)) read = ConfigSchema(text).read()
        return read.topology?.let { it.copy(extensions = it.extensions.copy(off = off.values.toList())) }
    }

    /** Takes the part each of [found] names out of the text; false when one of them names no part and stops the
     *  start, or when a quote is open somewhere: the part could then take the tables after it along unsaid. */
    fun leaveOut(found: List<TopologyFinding>): Boolean {
        val config = ConfigParts(text)
        val open = config.unclosed()
        findings += found + open
        if (open.isNotEmpty()) return false
        val parts = found.mapNotNull(config::partOf)
        parts.forEach { off.merge(it.part, it, SwitchedOff::and) }
        text = config.without(parts.map { it.part })
        return parts.size == found.size
    }

    /** [topology] with what went off, in file order, and what goes off in the tables read [apart]. */
    fun withOff(topology: Topology, apart: ConfigExtensions): Topology {
        val all = LinkedHashMap(off)
        apart.switchedOff(ConfigParts(source)).forEach { all.merge(it.part, it, SwitchedOff::and) }
        val ordered = all.values.sortedBy { it.line ?: Int.MAX_VALUE }
        return topology.copy(extensions = topology.extensions.copy(off = ordered))
    }
}
