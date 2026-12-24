// NEW: trace cost (Oct 25, Dec 24). Text the pack already holds is named again without being encoded, scanned or
// hashed. These pin what no such shortcut may change: every body reads back exactly, and is stored as exactly the
// chunks the plain Gear rule cuts, both written here from their definitions. They do so over busy days whose sessions
// interleave and rewrite their history, for bodies one char away from a stored one at every cut, where a chunk's bytes
// can depend on the char after it, and for runs that hold no Gear boundary. The others pin what the shortcut is for, a
// stored chunk found by its text wherever a body repeats it and however many others open alike, and what it may cost, a
// bounded share of the heap.
package splice.head.trace.body

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.head.syntheticHeapBudget
import splice.head.trace.TraceAsk
import splice.head.trace.TraceRows
import splice.storage.DayBodyBudget
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.random.Random

private const val HEAD = "synthetic"
private const val DAY = "$HEAD-2026-10-25.jsonl"
private val BODY_FIELDS = listOf("request" to "body", "response" to "text", "client" to "body", "answer" to "body")

// why: three seeded days of about ten megabytes of body text each, so the property runs in seconds.
private val BUSY_DAY_SEEDS = listOf(25, 26, 27)

// why: bodies of two or three chunks, enough of them that some chunk ends in every way one can: inside a pair or an
// escape, right after a lone half, and between two chars.
private val EDITED_SEEDS = 1..32
private const val EDITED_CHARS = 8_000

// why: a chunk's bytes depend on its own chars and on the one after a surrogate half, so an edit two chars either side
// of a cut reaches everything a cut can touch.
private val EDIT_REACH = -2..2

// why: a plain char, two that are escaped, NUL among them, which fills nothing up unseen, and each half of a surrogate
// pair, which can make a pair of a lone neighbour or break one up.
private val STAND_INS = listOf("x", "\n", "\u0000", "\uD83D", "\uDE00")

// why: forty conversations' bodies are ten times what the pack's memory of recent bodies held until Dec 24.
private const val OTHER_CONVERSATIONS = 40
private const val HISTORY_CHARS = 120_000
private const val MESSAGE_CHARS = 2_000
private const val OTHER_CHARS = 30_000
private const val HISTORY_SEED = 2412

// why: the design serves 50 to 70 sessions at once, and each may send a chunk of its own that opens like the others'.
private const val DAEMON_SESSIONS = 64

// why: past the opening a chunk is found by, and short of the least a chunk spans.
private const val OWN_LINE_AT = 1_000

// why: longer than the opening a chunk is found by, so that texts padded to it open alike, a few at a time.
private const val LONG_OPENING = 600
private const val ALIKE = 3

// why: plain ASCII, one byte each with no escape, so a run of one is a run of one byte value.
private val RUN_CHARS = ('a'..'z').map(Char::toString)

// why: four bytes each, so chunks of one run that open after a different number of a pair's bytes differ in every byte.
private val RUN_PAIRS = listOf("😀", "🧭", "𝄞", "🚀", "🦀")

// why: the bytes of the pair a CHUNK_MAX chunk can end after, by how many single bytes come before the run.
private val RUN_LEADS = 0..3

// why: two CHUNK_MAX chunks of a run of pairs and a tail too short to be looked for by the same opening as they are, so
// that the last chunk remembered by how the run goes on is whole when the next body asks for it.
private const val RUN_OF_PAIRS = 2 * CHUNK_MAX / 4 + 100

// why: two whole CHUNK_MAX chunks of a run, the first of them opening with the quote.
private const val RUN_PROBE_BYTES = 2 * CHUNK_MAX

// why: 200 KiB of a run is three CHUNK_MAX chunks and a remainder, and the tail is 140 KiB of another past the chunk
// two bodies share.
private const val RUN_BYTES = 200 * 1024
private const val RUN_TAIL_BYTES = 140 * 1024

class TraceKnownTextTest {
    @Test
    fun `busy days store every body as the plain rule's chunks and read each one back exactly`(@TempDir dir: Path) {
        val oracle = Oracle()
        val mismatches = BUSY_DAY_SEEDS.flatMap { seed ->
            val folder = Files.createDirectory(dir.resolve("day-$seed"))
            val day = folder.resolve(DAY)
            val records = BusyDay(seed).records()
            val bodies = TraceBodies(heap = syntheticHeapBudget(), log = LogSink {})
            val lines = records.map { bodies.encode(it, day) }
            Files.write(day, joined(lines))
            val read = TraceRows(heap = syntheticHeapBudget()).turns(folder, HEAD, TraceAsk(last = records.size))
            val back = read.flatMap { it.attempts + listOfNotNull(it.turn) }
            println("TRACE_KNOWN_TEXT_DAY seed=$seed records=${records.size} body_chars=${oracle.chars(records)}")
            oracle.mismatches("day $seed", records, lines.map(::parsed), back)
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `a body one char away from a stored one at any cut is stored as the plain rule's chunks`(@TempDir dir: Path) {
        val oracle = Oracle()
        val bases = EDITED_SEEDS.map { Prose.wild(Random(it), EDITED_CHARS) }
        val cuts = bases.map { oracle.marks(it).drop(1) }
        val ends = bases.zip(cuts).flatMap { (base, marks) -> marks.map { cutEnd(base, it) } }.toSet()
        assertEquals(CutEnd.entries.toSet(), ends, "the bodies hold a cut of every kind")
        val mismatches = bases.indices.flatMap { at ->
            val base = bases[at]
            val edits = cuts[at].flatMap { mark -> EDIT_REACH.map { mark.char + it } }
                .filter { it in base.indices }.distinct().flatMap { edits(base, it) }
            // Each edit meets the stored body's chunks, as that comes again before it, then those of the edit before.
            stored("edited $at", edits.flatMap { listOf(base, it) } + edits, dir.resolve("$at-$DAY"), oracle)
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `runs that hold no Gear boundary are cut at CHUNK_MAX and read back exactly`(@TempDir dir: Path) {
        val oracle = Oracle()
        val (first, second) = oracle.runs(RUN_CHARS)
        val pair = oracle.runs(RUN_PAIRS).first()
        // The first two open with the quote and CHUNK_MAX - 1 of the first char, which the rule cuts at CHUNK_MAX. The
        // chunk after it is 64 KiB of the first char in one body and of the second in the other. The others are one run
        // of a pair, whose chunks open after a different number of a pair's bytes in each body.
        val texts = listOf(first.repeat(RUN_BYTES), first.repeat(CHUNK_MAX - 1) + second.repeat(RUN_TAIL_BYTES)) +
            RUN_LEADS.map { first.repeat(it) + pair.repeat(RUN_OF_PAIRS) }
        assertEquals(emptyList<String>(), stored("runs", texts, dir.resolve(DAY), oracle))
    }

    @Test
    fun `every stored chunk a later body repeats is found by its text, whatever other conversations stored between`(
        @TempDir dir: Path,
    ) {
        val oracle = Oracle()
        val heap = syntheticHeapBudget()
        val known = TraceKnownText(heap)
        val history = Prose.mixed(Random(HISTORY_SEED), HISTORY_CHARS)
        val others = (1..OTHER_CONVERSATIONS).map { Prose.mixed(Random(HISTORY_SEED + it), OTHER_CHARS) }
        val file = dir.resolve("$DAY.bodies2")
        val stored = TraceBodyPack(file, TracePackIndex(heap), budget = DayBodyBudget(minFreeBytes = 0)).use { pack ->
            (listOf(history) + others).flatMap { text -> TraceChunker(text, pack, known, heap).use { it.parts() } }
        }.map { it.hash }.toSet()
        // As Claude Code sends the next request: an early message rewritten, and a new one before the system prompt.
        val early = whole(history, HISTORY_CHARS / 8)
        val late = whole(history, HISTORY_CHARS / 2)
        val message = Prose.mixed(Random(HISTORY_SEED - 1), MESSAGE_CHARS)
        val rewritten = whole(history, early + MESSAGE_CHARS)
        val next = history.substring(0, early) + message + history.substring(rewritten, late) + message +
            history.substring(late)
        val chunks = oracle.chunks(next).map { it.hash }
        val found = oracle.marks(next).map { known.find(next, it)?.part?.hash }
        assertEquals(chunks.map { hash -> hash.takeIf { it in stored } }, found)
        val repeated = found.count { it != null }
        assertTrue(repeated >= chunks.size * 3 / 4, "the body repeats most of its history: $repeated of ${chunks.size}")
    }

    @Test
    fun `chunks that open alike are each found by their own text, one for each of a daemon's sessions`(
        @TempDir dir: Path,
    ) {
        val oracle = Oracle()
        val heap = syntheticHeapBudget()
        val known = TraceKnownText(heap)
        // Every session sends the same text but for a line of its own, well past the opening of the chunk it falls in.
        // Some of the lines are as long as each other.
        val shared = Prose.mixed(Random(HISTORY_SEED), HISTORY_CHARS)
        val at = whole(shared, oracle.marks(shared)[2].char + OWN_LINE_AT)
        val bodies = List(DAEMON_SESSIONS) { shared.substring(0, at) + "session $it" + shared.substring(at) }
        TraceBodyPack(dir.resolve("$DAY.bodies2"), TracePackIndex(heap), budget = DayBodyBudget(minFreeBytes = 0))
            .use { pack -> bodies.forEach { body -> TraceChunker(body, pack, known, heap).use { it.parts() } } }
        val found = bodies.map { body -> oracle.marks(body).map { known.find(body, it)?.part?.hash } }
        assertEquals(bodies.map { body -> oracle.chunks(body).map { it.hash } }, found)
    }

    @Test
    fun `the memory of stored text stops growing once it is full, and holds what came last or was asked for since`() {
        val heap = syntheticHeapBudget()
        val known = TraceKnownText(heap)
        val start = TraceMark(TRACE_LITERAL_OPENS, 0)
        val texts = List(2 * TRACE_KNOWN_CHUNKS) { "${it / ALIKE}".padEnd(LONG_OPENING) + it }
        val found = { text: String -> known.find(text, start)?.part?.hash == text }
        val (first, last) = texts.chunked(TRACE_KNOWN_CHUNKS)
        val free = heap.available.value
        val (full, twice) = listOf(first, last).map { half ->
            val asked = half.count { text ->
                val _ = known.keep(text, start, TraceMark(text.length + 1, 0), TracePart(text, 0L, text.length))
                // A conversation that goes on asks for its first chunk again at every turn.
                found(texts.first())
            }
            assertEquals(half.size, asked, "what is asked for all along is held all along")
            free - heap.available.value
        }
        // A chunk is charged for before the one it takes the room of is let go.
        assertTrue(twice <= full + full / 100) { "$full bytes of the heap once full, $twice after twice as much text" }
        val unused = first.drop(ALIKE).dropLast(ALIKE)
        assertEquals(0, unused.count(found), "what came first and was not asked for has made room")
        // Those that open alike go together, and the ones still asked for take the room of as many more.
        assertEquals(emptyList<String>(), last.drop(2 * ALIKE).filterNot(found), "what came last is held")
    }

    /** What is wrong with how [texts] are stored, one after another, in the pack of [day], or read back from it. */
    private fun stored(label: String, texts: List<String>, day: Path, oracle: Oracle): List<String> {
        val bodies = TraceBodies(heap = syntheticHeapBudget(), log = LogSink {})
        return texts.flatMapIndexed { at, text ->
            val record = turn("t$at", text)
            val line = parsed(bodies.encode(record, day))
            oracle.mismatches("$label $at", listOf(record), listOf(line), listOf(bodies.hydrate(line, day)))
        }
    }

    /** [base] with the char at [at] replaced, one put before it, or the body ended there by one, for each stand-in; and
     *  with that char gone, and the text before it and from it on alone. */
    private fun edits(base: String, at: Int): List<String> {
        val before = base.substring(0, at)
        val after = base.substring(at)
        return STAND_INS.flatMap { listOf(before + it + after.drop(1), before + it + after, before + it) } +
            listOf(before + after.drop(1), before, after)
    }

    private fun turn(id: String, body: String): JsonObject = buildJsonObject {
        put("kind", "turn")
        put("turn", id)
        put("ts", 1_793_000_000_000L)
        put("head", HEAD)
        put("model", "m")
        put("client", buildJsonObject { put("body", body) })
    }
}

/** One chunk as a body reference names it: its raw bytes' SHA-256 in hex and their length. */
private data class Chunk(val hash: String, val bytes: Int)

/** What a chunk ends in: the kinds of char whose bytes, or whose neighbour's, can cross a cut. */
private enum class CutEnd {
    INSIDE_A_PAIR,
    AFTER_A_PAIR,
    INSIDE_A_LONE_HALF,
    AFTER_A_LONE_HIGH_HALF,
    INSIDE_ANOTHER_CHAR,
    BETWEEN_OTHER_CHARS,
}

/** What the chunk of [text] that ends at [cut] ends in. */
private fun cutEnd(text: String, cut: TraceMark): CutEnd {
    val inside = cut.skip > 0
    val at = if (inside) cut.char else cut.char - 1
    return when {
        !text[at].isSurrogate() -> if (inside) CutEnd.INSIDE_ANOTHER_CHAR else CutEnd.BETWEEN_OTHER_CHARS
        paired(text, at) -> if (inside) CutEnd.INSIDE_A_PAIR else CutEnd.AFTER_A_PAIR
        inside -> CutEnd.INSIDE_A_LONE_HALF
        text[at].isHighSurrogate() -> CutEnd.AFTER_A_LONE_HIGH_HALF
        else -> CutEnd.BETWEEN_OTHER_CHARS
    }
}

/** Whether the surrogate half at [at] has its partner beside it. */
private fun paired(text: String, at: Int): Boolean = if (text[at].isHighSurrogate()) {
    text.getOrNull(at + 1)?.isLowSurrogate() == true
} else {
    text.getOrNull(at - 1)?.isHighSurrogate() == true
}

/** The plain Gear rule, from its definition rather than from TraceChunker. GEAR[b] is the first 8 bytes, big-endian,
 *  of the SHA-256 of the single byte b. Each byte shifts the value left one bit and adds its entry. A cut falls at the
 *  first count at or past CHUNK_MIN whose value has its low CHUNK_TARGET-1 bits clear, or at CHUNK_MAX, and the value
 *  restarts at each cut. What is left after the last cut is the last part. */
private object PlainGear {
    private val gear = LongArray(1 shl Byte.SIZE_BITS) { ByteBuffer.wrap(sha(byteArrayOf(it.toByte()))).long }

    /** Where each part of [bytes] ends, the last at its end. */
    fun cuts(bytes: ByteArray): IntArray {
        val ends = ArrayList<Int>()
        var start = 0
        var value = 0L
        for (at in bytes.indices) {
            value = (value shl 1) + gear[bytes[at].toInt() and BYTE_MASK]
            val count = at + 1 - start
            val boundary = count >= CHUNK_MIN && clear(value)
            if (boundary || count == CHUNK_MAX) {
                ends += at + 1
                start = at + 1
                value = 0L
            }
        }
        if (start < bytes.size) ends += bytes.size
        return ends.toIntArray()
    }

    fun chunks(bytes: ByteArray): List<Chunk> {
        var start = 0
        return cuts(bytes).map { end ->
            Chunk(hex(sha(bytes, start, end - start)), end - start).also { start = end }
        }
    }

    private fun clear(value: Long): Boolean = (value and (CHUNK_TARGET - 1).toLong()) == 0L
}

private const val BYTE_MASK = 0xff

/** The plain rule's chunks of each body's literal bytes, held against what the trace stored and read back. */
private class Oracle {
    // The edits come back to one stored body hundreds of times.
    private val cut = HashMap<String, List<Chunk>>()

    /** [text] as the JSON string literal a trace stores, from its definition. */
    fun literal(text: String): ByteArray = buildString(text.length + 2) {
        append('"')
        text.indices.forEach { append(spelled(text, it)) }
        append('"')
    }.toByteArray()

    /** Where each of the plain rule's chunks starts in [text]: the last char that starts at or before the cut, so past
     *  a pair's second half, which has no bytes of its own, and how many bytes of it come before the cut. */
    fun marks(text: String): List<TraceMark> {
        val starts = IntArray(text.length + 2)
        starts[0] = 1
        text.indices.forEach { starts[it + 1] = starts[it] + spelled(text, it).toByteArray().size }
        starts[text.length + 1] = starts[text.length] + 1
        var char = 0
        val cuts = PlainGear.cuts(literal(text)).dropLast(1).map { cut ->
            while (starts[char + 1] <= cut) char++
            TraceMark(char, cut - starts[char])
        }
        return listOf(TraceMark(TRACE_LITERAL_OPENS, 0)) + cuts
    }

    /** What the char at [at] is written as: a short escape, or its code in hex when it is any other control character
     *  or a surrogate half without its partner, or itself. A pair is written whole at its first half. */
    private fun spelled(text: String, at: Int): String {
        val char = text[at]
        return when {
            char in SHORT_ESCAPES -> SHORT_ESCAPES.getValue(char)
            char < ' ' || char.isSurrogate() && !paired(text, at) -> "\\u%04x".format(char.code)
            char.isHighSurrogate() -> text.substring(at, at + 2)
            char.isLowSurrogate() -> ""
            else -> char.toString()
        }
    }

    fun chunks(text: String): List<Chunk> = cut.getOrPut(text) { PlainGear.chunks(literal(text)) }

    /** The [units] whose runs the plain rule cuts only at CHUNK_MAX. Past 64 bytes of a run Gear's value repeats with
     *  the unit, so a run has a boundary in every unit or in none, and nearly every unit has none. */
    fun runs(units: List<String>): List<String> = units.filter { unit ->
        chunks(unit.repeat(RUN_PROBE_BYTES / unit.toByteArray().size)).dropLast(1).all { it.bytes == CHUNK_MAX }
    }

    fun chars(records: List<JsonObject>): Long =
        records.sumOf { record -> BODY_FIELDS.sumOf { (section, field) -> body(record, section, field)?.length ?: 0 } }
            .toLong()

    /** Each body of [records] that [stored] does not keep as the plain rule's chunks, or [back] does not read back. */
    fun mismatches(
        label: String,
        records: List<JsonObject>,
        stored: List<JsonObject>,
        back: List<JsonObject>,
    ): List<String> {
        if (back.size != records.size) return listOf("$label: ${back.size} records read back of ${records.size}")
        return records.indices.flatMap { at ->
            BODY_FIELDS.mapNotNull { (section, field) ->
                body(records[at], section, field)?.let { text ->
                    val reference = (stored[at][section] as? JsonObject)?.get(field) as? JsonObject
                    when {
                        body(back[at], section, field) != text -> "$label record $at: $section reads back other text"
                        reference == null -> "$label record $at: $section stored no reference"
                        parts(reference) != chunks(text) -> "$label record $at: $section is not the plain rule's chunks"
                        else -> null
                    }
                }
            }
        }
    }

    private fun parts(reference: JsonObject): List<Chunk> = chunksOf(reference.getValue("parts").jsonArray)
}

/** The chunks a literal's [parts] name, in order. */
private fun chunksOf(parts: JsonArray): List<Chunk> = parts.map { part ->
    val fields = part.jsonObject
    Chunk(fields.getValue("hash").jsonPrimitive.content, fields.getValue("bytes").jsonPrimitive.int)
}

/** A body's text, or null where the record holds none or holds a reference instead. */
private fun body(record: JsonObject, section: String, field: String): String? =
    ((record[section] as? JsonObject)?.get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun parsed(line: ByteArray): JsonObject = Json.parseToJsonElement(line.decodeToString()).jsonObject

private fun joined(lines: List<ByteArray>): ByteArray =
    ByteArrayOutputStream().also { out -> lines.forEach(out::write) }.toByteArray()

private fun sha(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, offset, length) }.digest()

private fun hex(digest: ByteArray): String = HexFormat.of().formatHex(digest)

// why: the characters JSON writes as a backslash and one letter.
private val SHORT_ESCAPES = mapOf(
    '"' to "\\\"",
    '\\' to "\\\\",
    '\n' to "\\n",
    '\r' to "\\r",
    '\t' to "\\t",
    '\b' to "\\b",
    '\u000c' to "\\f",
)

/** [at], moved off the second half of a surrogate pair, so a cut or an edit there keeps the pair whole. */
private fun whole(text: String, at: Int): Int {
    val low = at in 1 until text.length && text[at].isLowSurrogate()
    return if (low && text[at - 1].isHighSurrogate()) at + 1 else at
}

/** Seeded text of what bodies carry: ASCII words, characters JSON escapes, two- and three-byte UTF-8, surrogate pairs
 *  and lone surrogates. */
private object Prose {
    private val words = listOf(
        "trace", "chunk", "body", "splice", "gear", "cut", "pack", "index", "turn", "history", "message", "tool",
        "result", "the", "a", "of", "to", "and", "conversation", "assistant", "user", "system", "file", "line",
    )
    private val escaped = listOf("\"", "\\", "\n", "\t", "\r", "\u0001", "\u001f", "\b")
    private val twoByte = listOf("café", "λόγος", "жизнь", "ñandú", "ø", "ß")
    private val threeByte = listOf("東京", "日本語", "₂₀₂₆", "→", "…", "한국어")
    private val pairs = listOf("😀", "🧭", "𝄞", "🚀", "🦀")
    private val lone = listOf(Char(0xD83D).toString(), Char(0xDE00).toString(), Char(0xDBFF).toString())
    private val pools = listOf(words, escaped, twoByte, threeByte, pairs, lone)

    /** Mostly words, the way a conversation reads. */
    fun mixed(random: Random, chars: Int): String = text(chars) {
        val pool = pools[drawn(random, MIXED_WEIGHTS)]
        append(pool[random.nextInt(pool.size)])
        if (random.nextInt(SPACE_ODDS) == 0) append(' ')
    }

    /** Any surrogate pair, half without a partner, escaped char or other char, each from all there are. A cut depends
     *  on the 13 bytes before it, so text drawn from a few emoji is hardly ever cut beside one. */
    fun wild(random: Random, chars: Int): String = text(chars) {
        when (drawn(random, WILD_WEIGHTS)) {
            0 -> appendCodePoint(random.nextInt(Character.MIN_SUPPLEMENTARY_CODE_POINT, Character.MAX_CODE_POINT + 1))
            1 -> append(random.nextInt(Char.MIN_HIGH_SURROGATE.code, Char.MIN_LOW_SURROGATE.code).toChar())
            2 -> append(random.nextInt(Char.MIN_LOW_SURROGATE.code, Char.MAX_LOW_SURROGATE.code + 1).toChar())
            3 -> append(escaped[random.nextInt(escaped.size)])
            else -> append(random.nextInt(Char.MIN_HIGH_SURROGATE.code).toChar())
        }
    }

    private fun text(chars: Int, step: StringBuilder.() -> Unit): String =
        buildString { while (length < chars) step() }

    /** An index into [weights], drawn as often as its weight says. */
    private fun drawn(random: Random, weights: IntArray): Int {
        var roll = random.nextInt(weights.sum())
        var at = 0
        while (roll >= weights[at]) roll -= weights[at++]
        return at
    }
}

// why: the share of words, escaped chars, two-byte, three-byte, pairs and lone halves.
private val MIXED_WEIGHTS = intArrayOf(70, 6, 8, 8, 6, 2)

// why: the share of pairs, high halves, low halves, escaped chars and any other char, so that some cut falls beside
// each.
private val WILD_WEIGHTS = intArrayOf(30, 20, 10, 10, 30)
private const val SPACE_ODDS = 3

/** A head's busy day as Claude Code sends it. Eight or more conversations are interleaved at random, so by a
 *  conversation's next turn several others have written theirs. Each turn repeats its
 *  conversation's whole history, in the client's layout with the cache marker on the newest message and in the
 *  upstream's layout. Now and then a turn rewrites a message deep in its history, or repeats a turn exactly. A few
 *  conversations carry most of the day, so their bodies grow several CHUNK_MAX long, while new ones stay under
 *  64 KiB. */
private class BusyDay(seed: Int) {
    private val random = Random(seed)
    private val sessions = BUSY_SESSIONS + random.nextInt(BUSY_SESSIONS_SPREAD)
    private val system = Prose.mixed(random, SYSTEM_CHARS)
    private val tools = Prose.mixed(random, TOOLS_CHARS)
    private val ephemeral = buildJsonObject { put("type", "ephemeral") }

    fun records(): List<JsonObject> {
        val histories = List(sessions) { mutableListOf<JsonObject>() }
        val last = arrayOfNulls<List<JsonObject>>(sessions)
        return (0 until BUSY_TURNS).flatMap { turn ->
            // The lower of two draws, so the first conversations are the busiest.
            val session = minOf(random.nextInt(sessions), random.nextInt(sessions))
            val again = last[session]?.takeIf { random.nextInt(PERCENT) < REPEAT_PERCENT }
            val records = again?.map { JsonObject(it + ("turn" to JsonPrimitive("t$turn"))) }
                ?: step(histories[session], "t$turn")
            records.also { last[session] = it }
        }
    }

    private fun step(history: MutableList<JsonObject>, id: String): List<JsonObject> {
        if (history.size > REWRITE_AFTER && random.nextInt(PERCENT) < REWRITE_PERCENT) {
            val at = random.nextInt(history.size / 2)
            history[at] = message(checkNotNull(body(history[at], "role")), Prose.mixed(random, RESULT_CHARS))
        }
        history += message("assistant", Prose.mixed(random, REPLY_CHARS + random.nextInt(REPLY_CHARS)))
        val read = random.nextInt(PERCENT) < LARGE_READ_PERCENT
        history += message("user", Prose.mixed(random, if (read) LARGE_READ_CHARS else random.nextInt(RESULT_CHARS)))
        val request = "request" to section("body", upstream(history))
        val client = "client" to section("body", client(history))
        return listOf(
            record("attempt", id, request, "response" to section("text", answer())),
            record("turn", id, client, "answer" to section("body", answer())),
        )
    }

    private fun section(field: String, text: String): JsonObject = buildJsonObject { put(field, text) }

    private fun answer(): String = Prose.mixed(random, 1 + random.nextInt(ANSWER_CHARS))

    private fun body(message: JsonObject, field: String): String? = (message[field] as? JsonPrimitive)?.content

    private fun client(history: List<JsonObject>): String = buildJsonObject {
        put("model", "m")
        val marked = history.mapIndexed { at, m ->
            if (at == history.lastIndex) JsonObject(m + ("cache_control" to ephemeral)) else m
        }
        put("messages", JsonArray(marked))
        put("system", system)
        put("tools", tools)
    }.toString()

    private fun upstream(history: List<JsonObject>): String = buildJsonObject {
        put("instructions", system)
        val input = history.map { m ->
            buildJsonObject {
                put("type", "message")
                put("content", checkNotNull(m["content"]))
                put("role", checkNotNull(m["role"]))
            }
        }
        put("input", JsonArray(input))
        put("tools", tools)
    }.toString()

    private fun record(kind: String, id: String, vararg sections: Pair<String, JsonObject>): JsonObject =
        buildJsonObject {
            put("kind", kind)
            put("turn", id)
            put("ts", 1_793_000_000_000L)
            put("head", HEAD)
            put("model", "m")
            sections.forEach { (name, content) -> put(name, content) }
        }

    private fun message(role: String, text: String): JsonObject = buildJsonObject {
        put("role", role)
        put("content", text)
    }
}

// why: eight to ten conversations, near what one busy head serves at once.
private const val BUSY_SESSIONS = 8
private const val BUSY_SESSIONS_SPREAD = 3
private const val BUSY_TURNS = 64
private const val PERCENT = 100
private const val REPEAT_PERCENT = 6
private const val REWRITE_PERCENT = 8
private const val REWRITE_AFTER = 6
private const val LARGE_READ_PERCENT = 8

// why: near what one Claude Code tool round adds, after a system prompt and tool list every request repeats; the
// first turns' bodies stay under 64 KiB, and a busy conversation's grow past three CHUNK_MAX.
private const val SYSTEM_CHARS = 6_000
private const val TOOLS_CHARS = 14_000
private const val REPLY_CHARS = 700
private const val RESULT_CHARS = 9_000
private const val LARGE_READ_CHARS = 36_000
private const val ANSWER_CHARS = 3_000
