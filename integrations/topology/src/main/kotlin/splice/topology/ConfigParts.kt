// NEW: 0.8.0 (a start leaves out only what is broken). Which part of splice.toml a finding belongs to, and the one
// place that finds, blanks, comments out or removes statements of the file. A part is the smallest piece that means
// something on its own: a provider, a head, a project's prompt, one switch of [daemon]. [server] and [share] are whole,
// because any line of theirs can be a limit on who connects.
package splice.topology

import kotlinx.serialization.json.JsonObject
import splice.core.topology.SwitchedOff
import splice.core.topology.TopologyFinding
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKeys
import splice.core.topology.toml.TomlKind
import splice.core.topology.toml.TomlScan
import splice.topology.toml.TomlTextPatch

public class ConfigParts(private val text: String) {
    private val keys = TomlKeys()
    private val pieces = ConfigPieces()
    private val called = PieceNames(text)
    private val entries = TomlScan(text).entries()
    private val breaks = text.indices.filter { text[it] == '\n' }
    private val blank = TomlTextPatch { statement ->
        statement.map { if (it == '\n' || it == '\r') it else ' ' }.joinToString("")
    }

    /** The statement [line] (from 1) is part of, or null for a blank line or a comment. */
    public fun at(line: Int): TomlEntry? = entries.firstOrNull { line in lineAt(it.start)..lineAt(it.end - 1) }

    /** The line that states [path], a finding's dotted path, else the line of the nearest table it sits in. A line
     *  inside a multi-line string states nothing, so an example in a prompt is never a table or a key. */
    public fun lineOf(path: String): Int? =
        generateSequence(plain(path).replace(INDEX, "")) { it.substringBeforeLast('.', "").ifEmpty { null } }
            .firstNotNullOfOrNull { wanted ->
                val stated = entries.filter { joined(it.path) == wanted }
                (stated.firstOrNull { it.kind == TomlKind.KEY } ?: stated.firstOrNull())?.let { lineAt(it.start) }
            }

    /** The part [finding] takes out, with its reason; null when it stops the start: a line nothing can be read from,
     *  the port or folder Splice is found by, or a path that names no statement of the file. */
    public fun partOf(finding: TopologyFinding): SwitchedOff? {
        val path = plain(finding.path)
        val piece = if (path in STOPS) null else own(finding, path) ?: holding(path)
        return piece?.let { off(it, finding, path) }
    }

    /** The text with [parts] blanked, every line keeping its number. */
    public fun without(parts: Collection<String>): String = edited(parts, blank)

    /** The text with every line of [parts] behind [prefix], a TOML comment. */
    public fun commented(parts: Collection<String>, prefix: String): String = edited(parts) { statement ->
        val lines = statement.removeSuffix("\n").split("\n").joinToString("\n") { prefix + it }
        if (statement.endsWith("\n")) "$lines\n" else lines
    }

    /** The text without the lines of [parts]. */
    public fun removed(parts: Collection<String>): String = edited(parts) { "" }

    /** Whether [tree], a topology in its canonical form, sets [part]. */
    internal fun statedIn(tree: JsonObject, part: String): Boolean =
        named(part)?.let { piece -> (listOf(piece.path) + piece.also).any { keys.at(tree, it) != null } } == true

    /** [part] alone, every other statement blanked, so what is wrong with it can be told from the rest. */
    internal fun only(part: String): String {
        val piece = named(part)
        val others = entries.filterNot { entry -> piece != null && (piece.covers(entry) || piece.holds(entry)) }
        return replaced(others, blank)
    }

    /** Every part that goes off whole, in file order. */
    internal fun wholes(): List<String> =
        entries.mapNotNull { pieces.whole(it.path) }.map { joined(it.path) }.distinct()

    /** Each line where a quote or bracket opens that nothing closes, in the tables [roots] names or in any: the
     *  statements after one may be read as its value, so nothing can be cut out of such a file. */
    internal fun unclosed(roots: Set<String>? = null): List<TopologyFinding> = entries
        .filter { !it.closed && (roots == null || it.path.first() in roots) }
        .map { TopologyFinding(FINDING_FILE, SYNTAX, lineAt(it.start)) }

    /** The key on [line], when that one line is its whole statement. */
    internal fun keyAt(line: Int): String? = at(line)
        ?.takeIf { it.kind == TomlKind.KEY && lineAt(it.start) == lineAt(it.end - 1) }
        ?.path?.takeIf { it.all(String::isNotEmpty) }?.let(::joined)

    /** The path of the setting [key], wherever it sits inside [part]. */
    internal fun pathOf(part: String, key: String): String =
        entries.firstOrNull { it.path.last() == key && joined(it.path).startsWith("$part.") }?.let { joined(it.path) }
            ?: "$part.$key"

    private fun lineAt(offset: Int): Int = breaks.binarySearch(offset).let { if (it < 0) -it else it + 1 }

    /** The path of a statement as one text. Its segments are already read, so a quote left in one is part of a name:
     *  the projects `/a'b` and `/ab` are two. */
    internal fun joined(path: List<String>): String = spaced(path.joinToString("."))

    /** A finding's path in the spelling of [joined]: quotes around a segment are off, and one inside a name stays. */
    private fun plain(path: String): String =
        spaced(path.replace(DELIMITED) { found -> found.groupValues.drop(1).joinToString("") })

    private fun spaced(path: String): String = path.trim().replace(DOTS, ".")

    private fun edited(parts: Collection<String>, edit: TomlTextPatch): String {
        val cut = parts.mapNotNull(::named)
        return replaced(entries.filter { entry -> cut.any { it.covers(entry) } }, edit)
    }

    private fun replaced(statements: List<TomlEntry>, edit: TomlTextPatch): String = buildString {
        var from = 0
        for (statement in statements) {
            append(text, from, statement.start)
            append(edit.of(text.substring(statement.start, statement.end)))
            from = statement.end
        }
        append(text, from, text.length)
    }

    /** The piece called [part], as [SwitchedOff.part] spells it. */
    private fun named(part: String): ConfigPiece? =
        entries.flatMap { pieces.of(it.path) }.firstOrNull { joined(it.path) == part } ?: stated(part)

    /** An unknown or retired setting is its own statement, outside the listeners, where it could be a limit. */
    private fun own(finding: TopologyFinding, path: String): ConfigPiece? =
        if (finding.inert && path.substringBefore('.') !in LISTENERS) stated(path) else null

    /** The table or key [path], whatever it is, when the file states it. */
    private fun stated(path: String): ConfigPiece? = entries.firstNotNullOfOrNull { entry ->
        (1..entry.path.size).map(entry.path::take).firstOrNull { joined(it) == path }
    }?.let { ConfigPiece(it, setting = true) }

    private fun holding(path: String): ConfigPiece? = entries.flatMap { pieces.of(it.path) }.filter { piece ->
        val own = joined(piece.path)
        path == own || path.startsWith("$own.") || path.startsWith("$own[") || path in piece.also.map(::joined)
    }.maxByOrNull { it.path.size }

    private fun off(piece: ConfigPiece, finding: TopologyFinding, path: String): SwitchedOff {
        val part = joined(piece.path)
        val inside = inside(part, path)
        val listener = piece.path.first() in LISTENERS
        val message = if (listener) finding.message.replace(REMOVE_IT, COULD_LIMIT) else finding.message
        val named = inside.isEmpty() || inside.substringAfterLast('.') in message.substringBefore(':')
        return SwitchedOff(
            part = part,
            reason = called.lost(piece) + if (named) message else "$inside $message",
            line = finding.line ?: lineOf(finding.path),
            setting = piece.setting,
            inert = finding.inert && piece.setting,
            names = called.names(piece),
            runsOn = called.runsOn(piece),
        )
    }

    /** The setting [path] names inside [part], or nothing when it is the part itself. */
    private fun inside(part: String, path: String): String = when {
        path == part -> ""
        path.startsWith("$part.") -> path.removePrefix("$part.")
        else -> path.substringAfterLast('.')
    }
}

/** The listeners other machines reach: any of their lines can be a limit on who connects. */
private val LISTENERS = setOf(SERVER_TABLE, SHARE_TABLE)

/** Without these nothing could find Splice, or it would start on empty keys and logins. */
private val STOPS = setOf("daemon.control_port", "daemon.state_dir", "defaults.controlPort")

private val DOTS = Regex("""\s*\.\s*""")

/** A segment in quotes, from the dot before it to the dot, the row or the end after it. */
private val DELIMITED = Regex("""(^\s*|\.\s*)(?:"([^"]*)"|'([^']*)')(?=\s*(?:\.|\[|$))""")
private val INDEX = Regex("""\[[^\]]*]$""")
private val REMOVE_IT = Regex("; remove (the line|it)$")
private const val COULD_LIMIT = "; it could be a limit on who connects"
