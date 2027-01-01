// The weights one attempt's stream reports (splice.core.wire.ModelStamp), read from each event as the server wrote it
// and before the dialect translates any of it. A turn that names its weights gets nothing of an attempt that did not
// prove them: the event that settles it is not handed on, and what the translator writes on the way out is gated
// (RoundEnd). An attempt starts with nothing proved, so a re-sent request never leans on an earlier answer.
package splice.head.transport

import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.turn.TurnOutcome
import splice.core.util.LogSink
import splice.core.wire.ModelStamps
import splice.core.wire.ServedModel
import splice.core.wire.StampRule
import splice.core.wire.Unproven
import splice.head.turn.TurnDrive

internal class StampWatch(private val rule: StampRule, private val drive: TurnDrive, private val log: LogSink) {
    private var settled = false

    /** Why the attempt's answer is withheld; null while nothing speaks against it. */
    @Volatile
    var withheld: Unproven? = null
        private set

    /** [payload], the data of the stream's next event. The first one alone may prove the weights. */
    fun read(payload: String) {
        if (!settled) return settle(ModelStamps.served(payload))
        if (rule.pin == null || withheld != null) return
        val again = ModelStamps.restated(payload) ?: return
        withheld = rule.unproven(again)?.also { log("[${drive.meta.route.upstreamModel}] ${rule.line(again)}\n") }
    }

    /** The stream ended. One that carried no event proved nothing. */
    fun ended() {
        if (!settled) settle(ServedModel.Unknown)
    }

    /** What the turn ends with where the answer is withheld, or null. */
    fun failure(): TurnOutcome.Failure? = withheld?.let { why ->
        TurnOutcome.Failure(
            cause = FailureCause.Splice.WeightsUnproven(why),
            at = Position(Moment.COMMITTED, streamBegan = true),
            evidence = FailureEvidence(why.code),
        )
    }

    private fun settle(served: ServedModel) {
        settled = true
        withheld = rule.unproven(served)
        drive.recordServed(served)
        if (rule.pin == null) return
        log("[${drive.meta.route.upstreamModel}] ${rule.line(served)}\n")
        if (withheld == null) drive.channel.statusGate?.proved()
    }
}
