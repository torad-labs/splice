package splice.share.relay

import splice.core.server.StreamEdit
import splice.core.server.StreamRefusal
import splice.http.SseFraming

/** The client's side of a stream relayed through [edit]: [wire], fed the server's bytes as they are read. */
internal class EditedWire(private val wire: QuietWire, private val edit: StreamEdit) {
    val refusal: StreamRefusal? get() = edit.refusal

    // What was read past the last whole event: the start of the next one.
    private val held = HeldEvents()

    /** The next [count] of the server's [bytes]. Every event they complete goes to the client at once. */
    suspend fun write(bytes: ByteArray, count: Int) {
        held.add(bytes, count)
        while (refusal == null) say(held.next() ?: return)
    }

    /** The server's stream reached its end: true when it ended whole, at the blank line that ends its last event, and
     *  then the stream is given what [edit] ends it with; false when it ended with an event that blank line never came
     *  for, a stream cut short of which nothing more is said: the relay ends it with its error event. */
    suspend fun end(): Boolean {
        val whole = held.end()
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
}
