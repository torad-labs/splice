package splice.server.ledger

import splice.core.turn.GymOutcome
import splice.core.turn.GymRequestObservation

/** Called after WatchedRelay has settled the client, before the asynchronous ledger write. */
internal object GymChatEnd {
    fun complete(request: GymRequestObservation, turn: LedgerTurn, status: Int) {
        val chat = turn.chat
        val read = chat?.reading
        val outcome = when {
            turn.gone -> GymOutcome.STOPPED
            turn.failedOwn || read == null -> GymOutcome.ERROR
            !read.validAnswer -> GymOutcome.ERROR
            RowOutcome.ofChat(read, chat.stream != null, status).outcome != Outcome.OK -> GymOutcome.ERROR
            read.spokeAtMs == null -> GymOutcome.EMPTY
            else -> GymOutcome.OK
        }
        request.completed(outcome, read?.measuredUsage)
    }
}
