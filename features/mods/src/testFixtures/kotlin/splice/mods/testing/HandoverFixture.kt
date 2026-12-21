package splice.mods.testing

import kotlinx.coroutines.CoroutineScope
import splice.core.util.LogSink
import splice.mods.handover.MOD_HANDOVER_BATCH_SIZE
import splice.mods.handover.MOD_HANDOVER_CAPACITY
import splice.mods.handover.MOD_HANDOVER_RECEIPT_MS
import splice.mods.handover.ModDelivery
import splice.mods.handover.ModHandover
import splice.storage.config.MgmtKey

/** Test a real sender against an app relay, using the sender's actual limits. */
class HandoverFixture(scope: CoroutineScope, port: Int, key: MgmtKey, log: LogSink) {
    private val sender = ModHandover(scope, port, key, log)

    fun offer(delivery: ModDelivery) = sender.offer(delivery)
    fun leave() = sender.leave()
    suspend fun finish() = sender.finish()
}

const val BATCH_SIZE: Int = MOD_HANDOVER_BATCH_SIZE
const val HANDOVER_CAPACITY: Int = MOD_HANDOVER_CAPACITY
const val RECEIPT_MS: Long = MOD_HANDOVER_RECEIPT_MS
