package splice.server.ledger

import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome

/** Called after WatchedRelay has settled the client, before the asynchronous ledger write. */
internal object ChatTurnLifecycle {
    fun complete(request: TurnLifecycleObserver, turn: LedgerTurn, status: Int) {
        val chat = turn.chat
        val read = chat?.reading
        val outcome = when {
            turn.gone -> TurnLifecycleOutcome.STOPPED
            turn.failedOwn || read == null -> TurnLifecycleOutcome.ERROR
            !read.validAnswer -> TurnLifecycleOutcome.ERROR
            RowOutcome.ofChat(read, chat.stream != null, status).outcome != Outcome.OK -> TurnLifecycleOutcome.ERROR
            read.spokeAtMs == null -> TurnLifecycleOutcome.EMPTY
            else -> TurnLifecycleOutcome.OK
        }
        request.completed(outcome, read?.measuredUsage)
    }
}
