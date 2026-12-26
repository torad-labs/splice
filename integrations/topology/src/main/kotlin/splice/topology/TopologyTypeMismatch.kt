// NEW: every key, table and word of splice.toml the schema proves wrong, all at once with their lines. The decoder
// stops at its first failure and may quote what was written; this reads the schema and the masked source instead. Moved
// out of TopologyLoader.kt on 2026-12-25, when it learned unknown tables, the keys of inline tables and the words of a
// setting that takes a fixed set.
package splice.topology

import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.TomlValueRead
import splice.core.config.RetiredKnob
import splice.core.config.retiredKnobsByKey
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKind
import splice.core.topology.toml.TomlScan

/** The TOML shape a setting is written as, and how to write it for the key [fix] is given. */
internal enum class TomlShape(val label: String) {
    QUOTED_STRING("quoted string"),
    INTEGER("integer"),
    BOOLEAN("boolean"),
    NUMBER("number"),
    TABLE("table"),
    ARRAY("array"),
    ;

    /** The one fix a finding prints. The example uses the key's own last segment and a placeholder, never the value
     *  that was there. */
    fun fix(key: String): String = when (this) {
        QUOTED_STRING -> "put the value in double quotes, as in ${key.substringAfterLast('.')} = \"...\""
        INTEGER -> "write a whole number, with no quotes"
        NUMBER -> "write a number, with no quotes"
        BOOLEAN -> "write true or false, with no quotes"
        TABLE -> "write it as a table, [$key], not as a single value"
        ARRAY -> "write it as an array, [ ... ]"
    }
}

/** Reports only what the schema and the masked source BOTH prove. The mask hides values and comments but preserves line
 *  numbers; parser exception text is never used, since it may quote a header credential. Asked only after ktoml refuses
 *  the input, so valid TOML is never regraded. */
internal object TopologyTypeMismatch {
    private val table = Regex("^[ \\t]*(\\[{1,2})(.+?)\\]{1,2}[ \\t]*$")
    private val segments = Regex("\\\"[^\\\"]+\\\"|'[^']+'|[A-Za-z0-9_-]+")
    private val assignment = Regex("^[ \\t]*([A-Za-z0-9_.-]+|\\?[ \\t]*)[ \\t]*=[ \\t]*(\\S)")
    private const val BROKEN_SECTION = "?"
    private const val NOT_A_SETTING = "is not a splice.toml setting; remove the line"
    private const val NOT_A_TABLE = "is not a splice.toml table; remove it"
    private val overrides = Regex("(heads|providers)\\.[^.]+\\.overrides")
    private val inlineEntry = Regex("[{},][ \\t]*([A-Za-z0-9_-]+)[ \\t]*=[ \\t]*(\\S)")

    /** EVERY finding the schema and the source prove, in file order: each wrong type, each table and key the schema
     *  does not declare, and each word a setting does not take. A retired knob is named as retired wherever it sits,
     *  its knob tables included, which take any key: once a fold field makes `[daemon]` undecodable, the knob check
     *  that would name the rest never runs. */
    fun all(text: String): List<TopologyFinding> {
        val found = lines(text).mapNotNull { line ->
            when {
                line.header -> header(line)
                else -> retiredKey(line) ?: unknownKey(line) ?: diagnoseLine(line)
            }
        }
        val judged = found.mapNotNull { it.line }.toSet()
        return (found + within(text).filterNot { it.line in judged }).sortedBy { it.line }
    }

    /** One line that opens a table ([listed] for `[[...]]`) or can state a key: its number, the table it opens or sits
     *  under, and its text as masked and as written. */
    private data class Line(
        val at: Int,
        val section: String,
        val masked: String,
        val source: String,
        val header: Boolean = false,
        val listed: Boolean = false,
    )

    /** The lines of [text] a finding can be about, over the masked text so a string or a comment can neither fake nor
     *  hide a key. A header the parser cannot read makes its section [BROKEN_SECTION] and its keys are not judged at
     *  all: they belong to no table anyone can name, and the parser's own error names that line. */
    private fun lines(text: String): List<Line> = buildList {
        var section = ""
        val sourceLines = text.lineSequence().iterator()
        TomlStructureMasker(text).mask().lineSequence().forEachIndexed { index, line ->
            val source = sourceLines.next()
            val header = table.matchEntire(line)
            if (header != null) {
                section = source.substring(checkNotNull(header.groups[2]).range)
                add(Line(index + 1, section, line, source, header = true, listed = header.groupValues[1].length > 1))
            } else if (line.trimStart().startsWith("[")) {
                section = BROKEN_SECTION
            } else if (section != BROKEN_SECTION) {
                add(Line(index + 1, section, line, source))
            }
        }
    }

    /** A header that opens no table of the schema, or opens a list as a table or a table as a list. */
    private fun header(line: Line): TopologyFinding? {
        val names = names(line.section)
        val unknown = names.indices.firstOrNull { fieldDescriptor(names.take(it + 1)) == null }
        val shape = expectedByKind[fieldDescriptor(names)?.kind]
        val why = when (shape) {
            null -> null
            TomlShape.TABLE -> "is one table; write it as [${line.section}]".takeIf { line.listed }
            TomlShape.ARRAY -> "is a list of tables; write it as [[${line.section}]]".takeUnless { line.listed }
            TomlShape.QUOTED_STRING, TomlShape.INTEGER, TomlShape.BOOLEAN, TomlShape.NUMBER ->
                "expects ${shape.label}: ${shape.fix(line.section)}"
        }
        return if (unknown != null) {
            TopologyFinding(names.take(unknown + 1).joinToString("."), NOT_A_TABLE, line.at, inert = true)
        } else {
            why?.let { TopologyFinding(line.section, it, line.at) }
        }
    }

    /** A retired knob's line: in `[daemon]` by the field it had there, in `[defaults]` or a head's or provider's
     *  overrides by its knob key. The words are the knob check's, so a file reads the same whether or not it
     *  decodes. */
    private fun retiredKey(line: Line): TopologyFinding? {
        val found = assignment.find(line.masked) ?: return null
        val table = names(line.section).joinToString(".")
        val member = names(written(line, found)).joinToString(".")
        val knob = when {
            table == "daemon" -> RetiredKnob.entries.firstOrNull { it.daemonField == member }
            table == "defaults" || overrides.matches(table) -> retiredKnobsByKey[member]
            else -> null
        }
        return knob?.let {
            TopologyFinding("$table.$member", "${it.retired}; remove the line", line.at, inert = true)
        }
    }

    private fun unknownKey(line: Line): TopologyFinding? {
        val found = assignment.find(line.masked) ?: return null
        val parent = fieldDescriptor(names(line.section)) ?: return null
        val names = names(written(line, found))
        val unknown = names.indices.firstOrNull { descend(parent, names.take(it + 1)) == null } ?: return null
        val key = listOf(line.section) + names.take(unknown + 1)
        return TopologyFinding(
            key.filter(String::isNotEmpty).joinToString("."),
            NOT_A_SETTING,
            line.at,
            inert = true,
        )
    }

    /** The key an [assignment] found on the masked line names, as it is written. */
    private fun written(line: Line, found: MatchResult): String =
        line.source.substring(checkNotNull(found.groups[1]).range).trim()

    private fun diagnoseLine(line: Line): TopologyFinding? {
        val found = assignment.find(line.masked) ?: return null
        val key = listOf(line.section, written(line, found)).filter(String::isNotEmpty).joinToString(".")
        val expected = expected(key)
        val actual = actual(found.groupValues[2].single())
        return when {
            expected == null || actual == null -> null
            !fits(actual, expected) -> wrongType(key, line.at, expected)
            actual == TomlShape.TABLE -> inlineMismatch(key, line.at, line.masked.substring(found.range.last))
            else -> null
        }
    }

    /** Inline tables can hold map values, e.g. extra_headers = { x = { ... } }. Inspect only
     *  masked entry keys and each value's first structural character, never the value's text. */
    private fun inlineMismatch(parent: String, line: Int, value: String): TopologyFinding? {
        for (entry in inlineEntry.findAll(value)) {
            val key = "$parent.${entry.groupValues[1]}"
            val expected = expected(key)
            val actual = actual(entry.groupValues[2].single())
            if (actual != null && expected != null) {
                if (!fits(actual, expected)) return wrongType(key, line, expected)
            }
        }
        return null
    }

    private fun wrongType(key: String, line: Int, expected: TomlShape): TopologyFinding =
        TopologyFinding(key, "expects ${expected.label}: ${expected.fix(key)}", line)

    /** What sits inside a value: a key an inline table does not take, and a word outside the few a setting takes. */
    private fun within(text: String): List<TopologyFinding> =
        TomlScan(text).entries().filter { it.kind == TomlKind.KEY }.flatMap { entry -> inside(text, entry) }

    private fun inside(text: String, entry: TomlEntry): List<TopologyFinding> {
        val value = TomlValueRead(text.substring(entry.valueStart, entry.valueEnd)).read()
        val field = fieldDescriptor(entry.path)
        if (value == null || field == null) return emptyList()
        val line = text.substring(0, entry.start).count { it == '\n' } + 1
        return judged(field, value, entry.path.joinToString(".")).map { it.copy(line = line) }
    }

    private fun judged(at: SerialDescriptor, value: JsonElement, path: String): List<TopologyFinding> = when (value) {
        is JsonObject -> value.flatMap { (name, held) ->
            val member = descend(at, listOf(name))
            if (member == null) {
                listOf(TopologyFinding("$path.$name", "is not a splice.toml setting; remove it", inert = true))
            } else {
                judged(member, held, "$path.$name")
            }
        }
        is JsonArray -> if (at.kind == StructureKind.LIST) {
            value.flatMap { judged(at.getElementDescriptor(0), it, path) }
        } else {
            emptyList()
        }
        is JsonPrimitive -> listOfNotNull(word(at, value, path))
    }

    private fun word(field: SerialDescriptor, value: JsonPrimitive, path: String): TopologyFinding? {
        val words = field.takeIf { it.kind == SerialKind.ENUM }?.let(::members) ?: return null
        val taken = words.joinToString(" or ") { "\"$it\"" }
        return TopologyFinding(path, "must be $taken").takeIf { value.isString && value.content !in words }
    }

    /** The TOML shape each serial kind is written as; a kind not listed (a byte, a char, an object, a polymorphic or
     *  contextual value) has no single spelling, so it names none. A lookup, not a `when`: the kind type is open to new
     *  cases. */
    private val expectedByKind: Map<SerialKind?, TomlShape> = mapOf(
        PrimitiveKind.STRING to TomlShape.QUOTED_STRING,
        SerialKind.ENUM to TomlShape.QUOTED_STRING,
        PrimitiveKind.INT to TomlShape.INTEGER,
        PrimitiveKind.LONG to TomlShape.INTEGER,
        PrimitiveKind.BOOLEAN to TomlShape.BOOLEAN,
        PrimitiveKind.FLOAT to TomlShape.NUMBER,
        PrimitiveKind.DOUBLE to TomlShape.NUMBER,
        StructureKind.MAP to TomlShape.TABLE,
        StructureKind.CLASS to TomlShape.TABLE,
        StructureKind.LIST to TomlShape.ARRAY,
    )

    private fun expected(key: String): TomlShape? = expectedByKind[fieldDescriptor(names(key))?.kind]

    private fun names(key: String): List<String> =
        segments.findAll(key).map { it.value.replace("\"", "").replace("'", "") }.toList()

    private fun fieldDescriptor(names: List<String>): SerialDescriptor? =
        descend(Topology.serializer().descriptor, names)

    /** What [names] lead to from [from], or null where the schema declares no such key. */
    private fun descend(from: SerialDescriptor, names: List<String>): SerialDescriptor? {
        var descriptor = from
        for (name in names) {
            descriptor = member(element(descriptor), name) ?: return null
        }
        return descriptor
    }

    private fun member(parent: SerialDescriptor, name: String): SerialDescriptor? {
        if (parent.kind == StructureKind.MAP) return parent.getElementDescriptor(1)
        if (parent.kind != StructureKind.CLASS) return null
        return members(parent).indexOf(name).takeIf { it >= 0 }?.let(parent::getElementDescriptor)
    }

    private fun members(descriptor: SerialDescriptor): List<String> =
        (0 until descriptor.elementsCount).map(descriptor::getElementName)

    /** What a list holds, or [descriptor] itself. */
    private fun element(descriptor: SerialDescriptor): SerialDescriptor =
        generateSequence(descriptor) { if (it.kind == StructureKind.LIST) it.getElementDescriptor(0) else null }.last()

    /** A value's first character cannot tell 0.20 from 20, so a digit fits a number as well as an integer, in a
     *  line's own value and inside an inline table alike. */
    private fun fits(actual: TomlShape, expected: TomlShape): Boolean =
        actual == expected || expected == TomlShape.NUMBER && actual == TomlShape.INTEGER

    private fun actual(first: Char): TomlShape? = when (first) {
        '?' -> TomlShape.QUOTED_STRING
        '{' -> TomlShape.TABLE
        '[' -> TomlShape.ARRAY
        't', 'f' -> TomlShape.BOOLEAN
        in '0'..'9', '-', '+' -> TomlShape.INTEGER
        else -> null
    }
}
