// NEW: server mode (docs/specs/server-mode.md, F4, openai-route). A relayed event stream that is read on its way to
// the client. A relay passes a head's stream on byte for byte; one that answers for a provider's own server reads that
// server's stream event by event, because what one event carries decides whether its client gets it (the usage an
// OpenAI-style client did not ask for) and what the stream must end with. Each event goes to the client the moment
// the server has written it whole, so the stream is still relayed as it comes. What an event means is the editor's
// to know, which keeps a server's wire out of this module: the relay only cuts the stream where SSE ends an event.
package splice.core.server

/** The error event that terminates an already-open stream, and the status the ledger should record. */
public data class StreamRefusal(val status: Int, val event: String)

/** What reads one relayed event stream, event by event. */
public interface StreamEdit {
    /** Set by [event] or [ending] instead of returning a normal event. No more events may follow it. */
    public val refusal: StreamRefusal? get() = null

    /** [event], one event of the server's stream without the blank line that ends it, as the client gets it: itself,
     *  another in its place, or null when the client gets none for it. */
    public fun event(event: String): String?

    /** The event a stream that ended whole is given after the server's last; null gives it none. A stream that was
     *  cut short is never given it: the relay ends that one with its own error event (HeadAnswers). */
    public fun ending(): String?
}
