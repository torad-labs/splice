// The bytes of an event stream that a relay has read and not passed on yet. An SSE reader acts on an event only at the
// blank line that ends it, so a relay holds an event until that line comes, however many reads it takes. A long event
// can take thousands of them: no byte is looked at for a line end twice, and the room for them doubles as they grow.
package splice.share.relay

internal class HeldEvents {
    // What is held stands from [first] up to [size]; no event ends before [scanned].
    private var bytes = ByteArray(FIRST_ROOM_BYTES)
    private var first = 0
    private var size = 0
    private var scanned = 0

    /** Holds the first [count] of [piece] after what is held already. */
    fun add(piece: ByteArray, count: Int) {
        if (size + count > bytes.size) makeRoom(count)
        piece.copyInto(bytes, size, 0, count)
        size += count
    }

    /** The next whole event, without the line ends around it, or null while none is whole. Events are cut at line ends,
     *  so no character is split. */
    fun next(): String? = eventEnd()?.let { end -> taken(end).decodeToString().trim('\r', '\n') }

    /** Every whole event held, byte for byte, or null while none is whole. */
    fun whole(): ByteArray? = generateSequence { eventEnd() }.lastOrNull()?.let(::taken)

    /** The stream reached its end, and what is left goes: true when that is no more than line ends, so the stream ended
     *  whole; false when it is an event whose blank line never came. */
    fun end(): Boolean = taken(size).all { it == LINE_FEED || it == CARRIAGE_RETURN }

    /** What is held up to [end], held no longer. */
    private fun taken(end: Int): ByteArray = bytes.copyOfRange(first, end).also {
        first = end
        scanned = end
    }

    /** Where the blank line of the next event ends (`\n\n`, or `\n\r\n` where lines end in `\r\n`), or null while that
     *  event is unfinished. */
    private fun eventEnd(): Int? {
        while (scanned < size) {
            val at = scanned++
            if (bytes[at] != LINE_FEED) continue
            val carried = at > first && bytes[at - 1] == CARRIAGE_RETURN
            if (endsLine(if (carried) at - 2 else at - 1)) return scanned
        }
        return null
    }

    private fun endsLine(at: Int): Boolean = at >= first && bytes[at] == LINE_FEED

    /** Room for [count] more bytes, and for as many as are held again, so what is held is moved rarely. */
    private fun makeRoom(count: Int) {
        val held = size - first
        val room = if (held + count > bytes.size / 2) ByteArray(2 * (held + count)) else bytes
        bytes.copyInto(room, 0, first, size)
        bytes = room
        scanned -= first
        first = 0
        size = held
    }
}

// The byte of `\n`, which ends an SSE line.
private const val LINE_FEED: Byte = 10

// The byte of `\r`, which a line's end may carry beside its `\n`: it is stepped over, and only a `\n` counts.
private const val CARRIAGE_RETURN: Byte = 13

// why: most events of a model's answer fit, and a stream of them never needs more.
private const val FIRST_ROOM_BYTES = 1024
