// NEW: trace cost (Dec 24, 2026). A request repeats its conversation's whole history, and only a body that opened like
// one of the last four the pack had written was spared encoding, scanning and hashing that history again. With a dozen
// conversations at once those four were mostly other conversations': of the text the two busiest heads encoded on
// Dec 24, 90% and 63% was in the pack already. Each chunk written lately is now remembered by the text it was cut from,
// whichever conversation wrote it and wherever in a body it lies, and is named again from that text alone.
//
// The reuse is exact. The Gear hash restarts at every cut, so where a chunk ends depends only on the text from the cut
// it starts at: the same text from a cut is the same chunk, whatever comes before it.
package splice.head.trace.body

import splice.core.memory.HeapCategory
import splice.core.memory.HeapOwners
import splice.core.memory.HeapReservations
import splice.core.util.LruSizing
import java.security.SecureRandom

// why: on Dec 24 a record of the head with the longest conversations named 64 chunks at the median and 397 at the 90th
// percentile, so this covers forty long conversations at once. Past it the chunks whose opening was unused longest go,
// and cost one more encoding.
internal const val TRACE_KNOWN_CHUNKS: Int = 1 shl 14

// why: conversations share the text around a line of their own, and each one's chunk there opens like the others'. When
// only the last of them was kept, two thirds of what the busiest head encoded again on Dec 24 was in the pack already.
// This keeps one each for the 50 to 70 sessions a daemon serves at once.
private const val TRACE_LOOK_ALIKES = 64

// why: a chunk's three prints, its entry's 64 hex digits, five small objects, its list and its map node take about 360
// bytes.
private const val TRACE_KNOWN_CHUNK_BYTES = 384L

// why: a chunk the rule cut holds at least CHUNK_MIN bytes and a char encodes to six at most, so it spans more chars
// than this. Reading as many at its end tells it from nearly every look-alike of another length.
private const val TRACE_OPENING_CHARS = 512

// why: a chunk can end inside a surrogate pair, or after a half whose spelling depends on the char that follows it.
private const val TRACE_LOOKAHEAD_CHARS = 2

// why: prints read the text 1K chars at a time, as its encoder does, never an array the size of a body.
private const val TRACE_PRINT_BLOCK_CHARS = 1024

// why: four 16-bit chars fill one long, which each step takes whole.
private const val TRACE_PRINT_STEP_CHARS = 4

// why: rotating by about half a long carries the high bits a multiplication fills back to where the next one spreads
// them.
private const val TRACE_PRINT_ROTATION = 31

/** 128 bits standing for a run of chars. A step can be undone, so two runs that differ within one step's four chars
 *  never share a print. Any other two share one by a chance below one in 2^60, even two written to: their author would
 *  have to guess both lanes' keys. */
internal data class TracePrint(val first: Long, val second: Long)

/** What carries one half of a print on. Its keys are drawn for each memory, so no text can be written to share the
 *  print of another, and are odd, so that every step can be undone. */
private class TracePrintLane {
    private val spread = SecureRandom().nextLong() or 1L
    private val turn = SecureRandom().nextLong() or 1L

    /** [half] carried on over one more [word]. */
    fun step(half: Long, word: Long): Long =
        java.lang.Long.rotateLeft(half + word * spread, TRACE_PRINT_ROTATION) * turn
}

/** The chunk [part] by the text it was cut from: the [print] of that text, the one of its [closing] chars alone, and
 *  where it ended, [chars] chars after the one it started at with [skip] bytes of the next char already in it. */
internal class TraceKnownChunk(
    val print: TracePrint,
    val closing: TracePrint,
    val chars: Int,
    val skip: Int,
    val part: TracePart,
) {
    /** Where the literal goes on after this chunk, in a text where it starts at [at]. */
    fun end(at: TraceMark): TraceMark = TraceMark(at.char + chars, skip)
}

/** The chunks one pack wrote or named lately, found by text. Encode runs on one file lane, so one block serves every
 *  print. */
internal class TraceKnownText(heap: HeapReservations) {
    // By opening, the one unused longest first, and of the chunks that open alike the one unused longest first.
    private val chunks = LinkedHashMap<TracePrint, MutableList<TraceKnownChunk>>(
        LruSizing.INITIAL_CAPACITY,
        LruSizing.LOAD_FACTOR,
        true,
    )
    private var count = 0
    private val lease = HeapOwners.charge(chunks, heap, 0L, HeapCategory.RECENT_HISTORY)
    private val block = CharArray(TRACE_PRINT_BLOCK_CHARS)
    private val firstLane = TracePrintLane()
    private val secondLane = TracePrintLane()

    /** The chunk that starts at [at] in [text], when one was cut from the same text, or null. */
    fun find(text: String, at: TraceMark): TraceKnownChunk? {
        val opening = opening(text, at)
        val alike = chunks[opening] ?: return null
        // Look-alikes of one length are held against one print, so the text is read whole once a length at most.
        val prints = HashMap<Int, TracePrint>()
        val found = alike.indexOfLast { chunk ->
            chunk.closing == closing(text, at, chunk.chars) &&
                chunk.print == prints.getOrPut(chunk.chars) { whole(text, at, chunk.chars, opening) }
        }
        return if (found < 0) null else alike.removeAt(found).also(alike::add)
    }

    /** [part], cut from [text] between [at] and [end]. A chunk the heap has no room to remember is only not found. */
    fun keep(text: String, at: TraceMark, end: TraceMark, part: TracePart): TraceKnownChunk {
        val opening = opening(text, at)
        val chars = end.char - at.char
        val chunk = TraceKnownChunk(whole(text, at, chars, opening), closing(text, at, chars), chars, end.skip, part)
        if (lease.resize((count + 1L) * TRACE_KNOWN_CHUNK_BYTES)) remember(opening, chunk)
        return chunk
    }

    /** Keeps [chunk] among those that open with [opening], in place of one of the same text whose entry was damaged. */
    private fun remember(opening: TracePrint, chunk: TraceKnownChunk) {
        val alike = chunks.getOrPut(opening) { ArrayList(1) }
        count -= alike.size
        alike.removeIf { it.print == chunk.print }
        alike += chunk
        if (alike.size > TRACE_LOOK_ALIKES) alike.removeAt(0)
        count += alike.size
        val openings = chunks.values.iterator()
        while (count > TRACE_KNOWN_CHUNKS) {
            count -= openings.next().size
            openings.remove()
        }
    }

    /** The print a chunk is found by: how it starts, at the literal's quote or inside a char, and its first chars. */
    private fun opening(text: String, at: TraceMark): TracePrint {
        val start = if (at.char == TRACE_LITERAL_OPENS) -1L else at.skip.toLong()
        val from = maxOf(at.char, 0)
        return printed(text, from, minOf(text.length, from + TRACE_OPENING_CHARS), TracePrint(start, start))
    }

    /** The print of the last chars that the bytes of a chunk [chars] long depend on. */
    private fun closing(text: String, at: TraceMark, chars: Int): TracePrint {
        val until = minOf(text.length, at.char + chars + TRACE_LOOKAHEAD_CHARS)
        return printed(text, maxOf(at.char, until - TRACE_OPENING_CHARS, 0), until, TracePrint(0L, 0L))
    }

    /** The print of every char the bytes of a chunk [chars] long depend on, carried on from its [opening], and of how
     *  many there are, which tells a chunk that ends its literal from one whose text goes on, and any chunk from a text
     *  that ends before it. */
    private fun whole(text: String, at: TraceMark, chars: Int, opening: TracePrint): TracePrint {
        val from = maxOf(at.char, 0)
        val until = minOf(text.length, at.char + chars + TRACE_LOOKAHEAD_CHARS)
        return step(printed(text, from + TRACE_OPENING_CHARS, until, opening), (until - from).toLong())
    }

    /** [print] carried on over [text] from char [from] up to [until]. */
    private fun printed(text: String, from: Int, until: Int, print: TracePrint): TracePrint {
        var carried = print
        var at = from
        while (at < until) {
            val size = minOf(until - at, block.size)
            text.toCharArray(block, 0, at, at + size)
            // Zeros fill the last step up; the count of chars tells them from a text's own.
            block.fill(Char(0), size, minOf(block.size, size + TRACE_PRINT_STEP_CHARS - 1))
            carried = steps(carried, size)
            at += size
        }
        return carried
    }

    /** [print] carried on over the block's first [size] chars. */
    private fun steps(print: TracePrint, size: Int): TracePrint {
        var first = print.first
        var second = print.second
        var k = 0
        while (k < size) {
            val word = Integer.toUnsignedLong(pair(k)) or (pair(k + 2).toLong() shl Int.SIZE_BITS)
            first = firstLane.step(first, word)
            second = secondLane.step(second, word)
            k += TRACE_PRINT_STEP_CHARS
        }
        return TracePrint(first, second)
    }

    /** The block's chars [k] and [k] + 1 as one int. A loop over a word's four chars made each print twice as slow. */
    private fun pair(k: Int): Int = block[k].code or (block[k + 1].code shl Char.SIZE_BITS)

    /** [print] carried on over one more [word]. */
    private fun step(print: TracePrint, word: Long): TracePrint =
        TracePrint(firstLane.step(print.first, word), secondLane.step(print.second, word))
}
