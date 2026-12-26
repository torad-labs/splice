// NEW: 0.8.0. The checks a file that decodes goes through before it serves, each finding with its line and its fix.
// Split from ConfigFindings.kt so the strict read and a start (StartConfig) ask the same ones.
package splice.topology

import splice.core.config.retiredKnobsByKey
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.gateway.ServingBoundMove
import java.nio.file.Path

/** [text] is the file the findings are about, for their lines. The roster check is left out: it needs the models a
 *  runtime discovers, which nothing has yet at a start, so it stays a per-head DEGRADED. */
internal class ConfigChecks(private val text: String, private val stateBase: Path, private val configDir: Path?) {
    private val config = ConfigParts(text)
    private val rows = ModelRowLine()

    /** What is wrong with a part by itself. */
    fun own(topology: Topology): List<TopologyFinding> =
        said(topology, asked(topology).own()) + said(topology, OperatorTelemetryFindings.of(topology))

    /** What is wrong between two parts that are each fine alone, such as one port for two listeners. */
    fun conflicts(topology: Topology): List<TopologyFinding> = said(topology, asked(topology).conflicts())

    /** What a start says and serves past. [runtimes] are asked here and nowhere else: what a local runtime serves right
     *  now never takes a part out. */
    fun warnings(
        topology: Topology,
        runtimes: LocalRowFindings,
        retired: RetiredSettings?,
    ): List<TopologyFinding> {
        val file = TopologyFindings.warnings(topology, configDir) + runtimes.of(topology).distinct()
        return file.map { it.copy(line = lineOf(it.path)) } + retired?.warnings(topology).orEmpty()
    }

    private fun asked(topology: Topology) = TopologyChecks(topology, stateBase = stateBase, configDir = configDir)

    private fun said(topology: Topology, findings: List<TopologyFinding>): List<TopologyFinding> {
        val moves = ServingBoundMove(topology)
        return findings.map {
            it.copy(message = withFix(it), line = it.line ?: lineOf(it.path), move = it.move ?: moves.of(it))
        }
    }

    /** A knob finding keeps boot's own reason as written (the console writer pins its exact text); here it says what to
     *  do about it too. A retired knob has no value left to fix, only its line to remove. */
    private fun withFix(finding: TopologyFinding): String = when {
        !finding.path.startsWith("defaults.") && !finding.path.contains(".overrides.") -> finding.message
        finding.path.substringAfterLast('.') in retiredKnobsByKey -> "${finding.message}; remove the line"
        else -> "${finding.message}; fix the value or remove the line"
    }

    /** The line of a finding about one model row (`providers.<p>.models[<id>]`), else its key's or its table's. */
    private fun lineOf(path: String): Int? = rows.of(text, path) ?: config.lineOf(path)
}
