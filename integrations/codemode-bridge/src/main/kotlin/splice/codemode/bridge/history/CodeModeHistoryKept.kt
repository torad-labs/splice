package splice.codemode.bridge.history

import splice.codemode.bridge.history.durable.CodeModeHistoryStorage
import splice.codemode.bridge.history.durable.CodeModeHistorySwept

/** A head's history files as the disk sees them: which the head holds now, and the sweep of the ones it let go. */
internal class CodeModeHistoryKept(
    private val storage: CodeModeHistoryStorage?,
    private val ledger: CodeModeUpstreamLedger,
) {
    /** Removes the journals of conversations last used before [beforeMs] that no request holds now. */
    fun sweep(beforeMs: Long): CodeModeHistorySwept? = storage?.sweep(beforeMs, ledger.hot())

    /** #525: the conversations whose history is held in memory now, which a retiring head lets go. */
    fun hot(): Set<String> = ledger.hot()

    /** Repository-level trim/clear for Settings and history-window cuts, sparing [protectedKeys] and [heldDigests]. */
    fun trimBefore(beforeMs: Long, protectedKeys: Set<String>, heldDigests: Set<String>) {
        val store = storage
        for (key in ledger.hot() - protectedKeys) {
            if (store != null && store.digest(key) in heldDigests) continue
            synchronized(ledger.lock(key)) {
                val trim = store?.shouldTrim(key, beforeMs) ?: (beforeMs == Long.MAX_VALUE)
                if (trim) {
                    ledger.forget(key)
                    store?.removeConversation(key)
                }
            }
        }
        if (store != null) {
            val stillHeld = (ledger.hot() + protectedKeys).mapTo(HashSet(), store::digest) + heldDigests
            store.trimBefore(beforeMs, stillHeld)
        }
    }
}
