// NEW: V4-457 Gear chunks of exact JSON body-literal bytes.
// 2026-10-05: chunks target 8 KiB. A client edits each body in several places per request (the cache marker
// moves, new messages land before the system prompt and tools), and the chunk around each edit is stored again
// whole: at a 32 KiB target that was most of what filled the day's pack.
// 2026-10-15: trace writing was 13% of the daemon's CPU (JFR, 90 s). A chunk's opening bytes are copied without Gear,
// which cannot cut there. The bytes written are unchanged.
// 2026-12-24: each chunk is looked up by its text before anything is encoded (TraceKnownText), wherever in the body it
// starts, and only text the pack does not know is encoded and cut. Until then a body skipped the opening it shared with
// one of four recent bodies, and guessed the cuts after it from the chunk that had followed each last time, which
// spared the Gear scan but neither the encoding nor the digest. The parts stored are unchanged.
package splice.head.trace.body

import splice.core.memory.HeapCapacityException
import splice.core.memory.HeapReservations
import splice.upstream.memory.JvmHeap
import java.nio.ByteBuffer
import java.security.MessageDigest

// why: Gear boundaries target 8 KiB, bounded below at 4 KiB and above at 64 KiB. Re-chunking the 2026-10-05
// packs at 4/8/64 KiB with zstd stored 113 MiB where 16/32/64 KiB raw stored 1023 MiB (claudex).
internal const val CHUNK_MIN: Int = 4 * 1024

// why: 8 KiB is the expected Gear boundary spacing, so an edit re-stores about 8 KiB rather than about 32 KiB.
internal const val CHUNK_TARGET: Int = 8 * 1024

// why: cap one pack entry at 64 KiB regardless of input content.
internal const val CHUNK_MAX: Int = 64 * 1024

// why: Gear shifts its value one bit per byte, so 64 bytes later it holds nothing of a byte, and its value where a
// chunk may be cut is the 64 bytes before that point alone.
private const val TRACE_GEAR_WINDOW: Int = Long.SIZE_BITS

// why: no cut is tested before CHUNK_MIN, so a chunk's bytes before this offset never reach a test and are never
// scanned.
private const val TRACE_GEAR_FROM: Int = CHUNK_MIN - TRACE_GEAR_WINDOW

// why: a cut falls where Gear's low bits below CHUNK_TARGET are clear, once every CHUNK_TARGET bytes on average.
private const val TRACE_GEAR_MASK: Long = CHUNK_TARGET - 1L

// why: an uncut chunk is under CHUNK_MAX after the bytes it skips, and one more block adds six bytes a char and two
// quotes.
private const val TRACE_CHUNK_BUFFER_BYTES: Int =
    CHUNK_MAX + UNICODE_ESCAPE_BYTES * (TRACE_LITERAL_BLOCK_CHARS + 1) + 2

// why: the chunk buffer and the encoder's block of 16-bit chars, rounded up for the few small objects around them.
private const val TRACE_CHUNKER_BYTES: Long = TRACE_CHUNK_BUFFER_BYTES + 4 * 1024L

// why: one deterministic Gear value for each possible input byte; SHA-256 makes the table platform independent.
private val GEAR = LongArray(1 shl Byte.SIZE_BITS) { byte ->
    ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(byte.toByte()))).long
}

/** Cuts [text]'s literal into stored parts, each from where the one before it ended. Its lease holds the buffer; the
 *  parts are in the record's own admission (TraceBodies.encodingBytes). */
internal class TraceChunker(
    private val text: String,
    private val pack: TraceBodyPack,
    private val known: TraceKnownText,
    heap: HeapReservations = JvmHeap.budget,
) : AutoCloseable {
    private val lease = heap.reserve(TRACE_CHUNKER_BYTES) ?: throw HeapCapacityException()
    private val buffer = ByteArray(TRACE_CHUNK_BUFFER_BYTES)
    private val literal = TraceLiteral(text, buffer)
    private val sha = MessageDigest.getInstance("SHA-256")

    // How much of the chunk being cut Gear has passed, and its value there.
    private var scanned = 0
    private var gear = 0L

    /** The parts, in order. A chunk the pack already holds for the same text is named with nothing encoded, once its
     *  entry proves intact; the plain rule cuts any other. */
    fun parts(): List<TracePart> {
        val parts = ArrayList<TracePart>()
        var at = TraceMark(TRACE_LITERAL_OPENS, 0)
        while (at.char <= text.length) {
            val chunk = known.find(text, at)?.takeIf { pack.current(it.part) } ?: cut(at)
            parts += chunk.part
            at = chunk.end(at)
        }
        return parts
    }

    override fun close() {
        lease.close()
    }

    /** Encodes from [at] a block at a time until the plain rule cuts a chunk or the literal ends, which ends its last
     *  one, and stores it. */
    private fun cut(at: TraceMark): TraceKnownChunk {
        scanned = TRACE_GEAR_FROM
        gear = 0L
        var next = at.char
        var block = next
        var start = 0
        var filled = 0
        var length = 0
        while (length == 0 && next <= text.length) {
            block = next
            start = filled
            filled = literal.block(block, start)
            next = literal.next
            length = scan(at.skip, filled)
        }
        if (length == 0) length = filled - at.skip
        sha.update(buffer, at.skip, length)
        val part = pack.put(buffer, at.skip, length, sha.digest())
        return known.keep(text, at, measure(block, start, at.skip + length), part)
    }

    /** The length the plain rule cuts the chunk at that opens at byte [from] of the [filled] ones, or 0 for no cut yet:
     *  the first at or past CHUNK_MIN where Gear, over the 64 bytes before, has its low bits clear, or CHUNK_MAX. */
    private fun scan(from: Int, filled: Int): Int {
        val until = minOf(filled - from, CHUNK_MAX)
        var value = gear
        var count = scanned
        while (count < until) {
            value = (value shl 1) + GEAR[buffer[from + count++].toUByte().toInt()]
            if (count >= CHUNK_MIN && (value and TRACE_GEAR_MASK) == 0L) return count
        }
        gear = value
        scanned = count
        return if (count == CHUNK_MAX) count else 0
    }

    /** Where in the text byte [cut] of the buffer lies: in the last block, which opened at place [block] and byte
     *  [start]. At a pair's exact end its second half, which has no bytes, is passed too, so no chunk starts on one. */
    private fun measure(block: Int, start: Int, cut: Int): TraceMark {
        var char = block
        var byte = start
        while (char <= text.length) {
            val width = literal.width(char)
            if (byte + width > cut) break
            byte += width
            char++
        }
        return TraceMark(char, cut - byte)
    }
}
