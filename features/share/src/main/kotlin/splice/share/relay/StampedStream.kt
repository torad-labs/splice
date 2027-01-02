// The weights a relayed stream reports (splice.core.weights.ModelStamp). Its first event with data is read before the
// client's status is chosen, and a stream for a call that names its weights is read on to its end: a server that
// changes its word ends it there, with the relay's error event and never with the ending of a whole one.
package splice.share.relay

import splice.core.server.StreamEdit
import splice.core.server.StreamRefusal
import splice.core.weights.ModelStamps
import splice.core.weights.ServedWeights
import splice.core.weights.StampRule
import splice.core.weights.Unproven
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice

/** The pieces of a stream as they are read ahead, up to its first event with data, which alone may report the weights. */
internal class FirstEvent {
    private val held = HeldEvents()
    private val stamps = ModelStamps()

    var served: ServedWeights = ServedWeights.Unknown
        private set

    /** True once [piece] completed that event. */
    fun completedBy(piece: ByteArray): Boolean {
        held.add(piece, piece.size)
        while (true) {
            val data = stamps.data(held.next() ?: return false) ?: continue
            served = stamps.served(data)
            return true
        }
    }
}

/** What the relay says of an answer it withholds from a client that named its weights. */
internal class WithheldWords(private val errors: RefusalVoice, private val who: String) {
    fun message(why: Unproven): String = when (why) {
        Unproven.MISMATCH -> "$who answered with other weights than this call asked for"
        Unproven.UNKNOWN -> "$who did not say which weights answered, so its answer was withheld"
    }

    fun event(why: Unproven): String = errors.event(errors.body(HttpStatus.BAD_GATEWAY, message(why), why.code))
}

/** [inner]'s reading of a stream, ended at the first event that takes back what [rule] was told. */
internal class StampedEdit(
    private val rule: StampRule,
    private val inner: StreamEdit?,
    private val words: WithheldWords,
) : StreamEdit {
    private val stamps = ModelStamps()
    private var broken: StreamRefusal? = null

    override val refusal: StreamRefusal? get() = broken ?: inner?.refusal

    override fun event(event: String): String? {
        val why = stamps.data(event)?.let(stamps::restated)?.let(rule::unproven)
        if (why != null) {
            broken = StreamRefusal(HttpStatus.BAD_GATEWAY, words.event(why))
            return null
        }
        return if (inner == null) event else inner.event(event)
    }

    override fun ending(): String? = inner?.ending()
}
