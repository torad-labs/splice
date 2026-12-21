package splice.share.relay

import splice.core.server.StreamEdit
import splice.core.server.StreamRefusal
import splice.http.SseFraming

/** The client's side of a stream relayed through [edit]: [wire], fed the server's bytes as they are read. */
internal class EditedWire(private val wire: QuietWire, private val edit: StreamEdit) {
    val refusal: StreamRefusal? get() = edit.refusal

    // What was read past the last whole event: the start of the next one.
    private var held = ByteArray(0)

    /** The next [count] of the server's [bytes]. Every event they complete goes to the client at once. */
    suspend fun write(bytes: ByteArray, count: Int) {
        held += bytes.copyOfRange(0, count)
        while (refusal == null) {
            val blank = blankLine() ?: return
            val event = text(blank.first)
            held = held.copyOfRange(blank.last + 1, held.size)
            say(event)
        }
    }

    /** The server's stream reached its end: true when it ended whole, at the blank line that ends its last event, and
     *  then the stream is given what [edit] ends it with; false when it ended with an event that blank line never came
     *  for, a stream cut short of which nothing more is said: the relay ends it with its error event. */
    suspend fun end(): Boolean {
        val whole = text(held.size).isEmpty()
        held = ByteArray(0)
        if (whole && refusal == null) edit.ending()?.let { send(it) }
        return whole
    }

    private suspend fun say(event: String) {
        if (event.isNotBlank()) edit.event(event)?.let { send(it) }
    }

    private suspend fun send(event: String) {
        val bytes = "$event${SseFraming.FRAME_SUFFIX}".toByteArray()
        wire.write(bytes, bytes.size)
    }

    /** The first [length] bytes held, as the event they are, without the line ends around it. Events are cut at line
     *  ends, so no character is split. */
    private fun text(length: Int): String = String(held, 0, length).trim('\r', '\n')

    /** The bytes of the blank line that ends the first event held (`\n\n`, or `\n\r\n` where lines end in `\r\n`), or
     *  null while that event is unfinished. */
    private fun blankLine(): IntRange? {
        for (at in 0 until held.size - 1) {
            if (held[at] != LINE_FEED) continue
            if (held[at + 1] == LINE_FEED) return at..at + 1
            if (held[at + 1] == CARRIAGE_RETURN && held.getOrNull(at + 2) == LINE_FEED) return at..at + 2
        }
        return null
    }
}
