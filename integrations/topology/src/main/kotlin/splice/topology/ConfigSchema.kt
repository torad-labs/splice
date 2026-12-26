// NEW: 0.8.0. What the schema makes of splice.toml: the topology it declares, or every finding of why it does not
// decode, each at a key path and a line and never with a value. Split from ConfigFindings.kt, which adds the checks a
// start makes on a file that decodes.
package splice.topology

import kotlinx.serialization.SerializationException
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyRuleViolation
import splice.core.util.SafeFailureText
import splice.core.util.TopologySlotsFailure

/** A decode: [topology], or [findings] and no topology. */
internal data class SchemaRead(val topology: Topology?, val findings: List<TopologyFinding>)

internal class ConfigSchema(private val text: String) {
    private val config = ConfigParts(text)

    fun read(): SchemaRead {
        val parts = TopologyFileParts(text)
        val structural = TomlStructurePreflight.failures(parts.rest).map(::structureFinding)
        // A structural finding is answered BEFORE any decode: a head roster written as an array of strings sends the
        // decoder into the loop the preflight exists to prevent, so the decoder never sees such a file.
        val decoded = if (structural.isEmpty()) decode(parts.rest) else null
        val desktop = parts.desktop.read
        val open = open(decodes = decoded?.isSuccess == true)
        val topology = decoded?.getOrNull()?.takeIf { open.isEmpty() && desktop.findings.isEmpty() }
        return if (topology != null) {
            SchemaRead(topology.copy(extensions = topology.extensions.copy(desktop = desktop.config)), emptyList())
        } else {
            val broken = decoded?.exceptionOrNull()?.let { undecodable(parts.rest, it) }
            val schema = broken ?: if (structural.isEmpty()) emptyList() else TopologyTypeMismatch.all(parts.rest)
            SchemaRead(null, (structural + open + schema + desktop.findings).distinct())
        }
    }

    /** Where a quote or bracket opens that nothing closes. The tables read apart from the schema have no parser to say
     *  so, and one of theirs would swallow whatever table comes next; in the schema's own the decoder is asked
     *  first. */
    private fun open(decodes: Boolean): List<TopologyFinding> = config.unclosed()
        .filter { !decodes || it.path.first() in APART }
        .map { TopologyFinding(FINDING_FILE, SYNTAX, config.lineAt(it.start)) }

    /** The decode as a value: its failure is a finding, never a throw out of a read. */
    private fun decode(schema: String): Result<Topology> = try {
        Result.success(TopologyLoader.decode(schema))
    } catch (broken: IllegalArgumentException) {
        Result.failure(broken)
    } catch (broken: SerializationException) {
        Result.failure(broken)
    } catch (broken: ClassCastException) {
        // ktoml's answer to a [table] where the schema has a list of them.
        Result.failure(broken)
    }

    /** A file the decode refused: the line the parser names for a syntax error, every wrong type and unknown key the
     *  schema proves, and only when neither says anything the parts that do not decode on their own. */
    private fun undecodable(schema: String, broken: Throwable): List<TopologyFinding> {
        val scanned = TopologyTypeMismatch.all(schema)
        val syntax = syntaxFinding(broken)?.takeIf { said -> scanned.none { it.line == said.line } }
        return (scanned + listOfNotNull(syntax)).ifEmpty { located(schema) }.ifEmpty {
            listOf(TopologyFinding(FINDING_FILE, WITHHELD))
        }
    }

    /** Which part a failure with no line belongs to: a missing required key, or a table's own rule. Each part is
     *  decoded alone, and the ones that fail are named. */
    private fun located(schema: String): List<TopologyFinding> {
        val apart = ConfigParts(schema)
        return apart.wholes().mapNotNull { part ->
            decode(apart.only(part)).exceptionOrNull()?.let { failure -> partFinding(part, failure) }
        }
    }

    private fun partFinding(part: String, failure: Throwable): TopologyFinding {
        val causes = generateSequence(failure) { it.cause }.take(MAX_CAUSES).toList()
        val rule = causes.filterIsInstance<TopologyRuleViolation>().firstOrNull()
        val slots = causes.filterIsInstance<TopologySlotsFailure>().firstOrNull()
        val missing = causes.firstNotNullOfOrNull { MISSING_KEY.find(it.message.orEmpty()) }?.groupValues?.get(1)
        return when {
            rule != null -> TopologyFinding(config.pathOf(part, rule.key), rule.message.orEmpty())
            slots != null -> TopologyFinding("$part.model_slots", slots.problem.detail)
            missing != null -> TopologyFinding(part, "needs $missing, which is not set")
            else -> TopologyFinding(part, WITHHELD_PART)
        }.let { it.copy(line = config.lineOf(it.path)) }
    }

    /** The parser's own "Line N:" prefix is the only part of its message read, and only its digits: the rest can quote
     *  the value on that line. It is that key's when the line holds the whole statement, else the file's. */
    private fun syntaxFinding(broken: Throwable): TopologyFinding? =
        PARSER_LINE.find(broken.message.orEmpty())?.let { found ->
            val line = found.groupValues[1].toInt()
            val key = config.keyAt(line)
            if (key == null) TopologyFinding(FINDING_FILE, SYNTAX, line) else TopologyFinding(key, SYNTAX_KEY, line)
        }

    /** A structural failure, whose line says which statement it is about. */
    private fun structureFinding(broken: IllegalArgumentException): TopologyFinding {
        val said = SafeFailureText.render(broken)
        val line = STRUCTURE_LINE.find(said)?.groupValues?.get(1)?.toInt()
        val path = line?.let(config::at)?.let { config.joined(it.path) }
        return TopologyFinding(path ?: FINDING_FILE, said.replace(STRUCTURE_LINE, ""), line)
    }
}

internal const val FINDING_FILE: String = "splice.toml"

private const val SYNTAX =
    "the parser cannot read this line; check it for a missing =, quote or bracket, or a value the setting rejects"
private const val SYNTAX_KEY =
    "cannot be read; check the line for a missing =, quote or bracket, or a value the setting rejects"
private const val WITHHELD =
    "the file cannot be decoded and the parser's text is withheld because it can quote values; check the last edit"
private const val WITHHELD_PART =
    "cannot be decoded and the parser's text is withheld because it can quote values; check the last edit"

/** The tables the schema decode never sees. */
private val APART = setOf("capabilities", "modes", "mods", "desktop")

// why: a decoder wraps a rule failure at most a few levels deep; the walk stops on a cyclic or runaway chain.
private const val MAX_CAUSES = 8

private val PARSER_LINE = Regex("^Line (\\d+):")
private val STRUCTURE_LINE = Regex(" \\(line (\\d+)\\)")
private val MISSING_KEY = Regex("Missing required property <([A-Za-z0-9_]+)>")
