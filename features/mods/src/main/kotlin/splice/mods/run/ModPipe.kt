package splice.mods.run

import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.WallClock
import splice.mods.events.TAGGED_REQUEST
import splice.mods.handover.ModDelivery
import splice.mods.handover.ModHandover
import splice.mods.handover.ModHandoverEvents
import splice.mods.install.InstalledMod
import java.io.OutputStream

private const val STUCK_MS = 30_000L // why: report a backed-up observer without withdrawing its actions
private const val REPLY_CAPACITY = 16 // why: session calls share one writer and cannot grow unbounded

internal class ModPipe(
    private val drops: ModDrops,
    private val log: ModLog,
    private val clock: WallClock,
    transferLoss: ModHandoverLoss,
    mod: InstalledMod,
    catalog: ModSurfaceCatalog,
) {
    val validateStart = mod.generation != null
    val project = mod.project
    private val queue = ModQueue(drops, transferLoss)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val replies = Channel<Pair<Long, JsonObject>>(REPLY_CAPACITY)
    val requests = ModExchange(mod, catalog, wake)

    @Volatile private var reason: String? = null

    @Volatile private var handover: ModHandover? = null

    val stuck: Boolean
        get() {
            val began = queue.writingSince
            return queue.pending && began > 0 && clock() - began >= STUCK_MS
        }

    fun offer(delivery: ModDelivery) {
        if (!queue.subscribes(delivery.event.name)) return delivery.event.done()
        if (queue.offer(delivery)) {
            wake.trySend(Unit)
        } else {
            val forwarder = handover
            when {
                delivery.event.name == TAGGED_REQUEST -> delivery.event.done()
                forwarder == null -> queue.drop(delivery)
                else -> forwarder.offer(delivery)
            }
        }
    }

    /** Events go to the next daemon from here on. The requests this mod already has are still answered. */
    fun handOver(forwarder: ModHandover) {
        handover = forwarder
        queue.handOver().forEach {
            if (it.event.name == TAGGED_REQUEST) it.event.done() else forwarder.prefix(it)
        }
    }

    fun loaded(names: Set<String>) {
        queue.subscriptions = names
        wake.trySend(Unit)
    }

    fun reply(id: Long, value: JsonObject) {
        if (replies.trySend(id to value).isFailure) drops.transport()
        wake.trySend(Unit)
    }

    fun handled() {
        queue.handled()
        wake.trySend(Unit)
    }

    fun finish(why: String) {
        reason = why
        requests.close()
        wake.trySend(Unit)
    }

    fun handoverLoss(): Long = queue.handoverLoss()

    fun close() {
        requests.close()
        queue.close()
        replies.close()
        wake.close()
    }

    suspend fun write(output: OutputStream, calls: ModCalls) {
        output.use { stream ->
            if (reason != null) return
            ModLine.write(stream, buildJsonObject { put("type", "start") })
            // Host acknowledges lifecycle envelopes after startup, without dispatching the hook twice.
            if (validateStart) ModLine.write(stream, ModEvent("mod.start", null, JsonObject(emptyMap())).message())
            while (reason == null) {
                log.reportDrops()
                if (!writeAvailable(stream, calls) && wake.receiveCatching().isClosed) return
            }
            ModLine.write(
                stream,
                buildJsonObject {
                    put("type", "stop")
                    put("reason", reason)
                },
            )
        }
    }

    private fun writeAvailable(stream: OutputStream, calls: ModCalls): Boolean {
        // Give each lane a turn. A handler awaiting its own sessions.list must not wait for an event ack.
        val replied = writeReply(stream, calls)
        val requested = reason == null && requests.write(stream)
        val observed = reason == null && writeEvent(stream)
        return replied || requested || observed
    }

    private fun writeReply(stream: OutputStream, calls: ModCalls): Boolean {
        val (id, reply) = replies.tryReceive().getOrNull() ?: return false
        if (!ModLine.write(stream, reply)) {
            drops.transport()
            ModLine.write(stream, calls.error(id, "The session list exceeds the mod pipe limit."))
        }
        return true
    }

    /** A project package hears its own lifecycle and only its own project's sessions and turns. */
    private fun heard(event: ModEvent): Boolean = when {
        project == null -> true
        event.sessionId == null -> event.name !in ModHandoverEvents.names
        else -> project.admits(event.sessionId)
    }

    private fun writeEvent(stream: OutputStream): Boolean {
        val names = queue.subscriptions?.takeIf { queue.writingSince == 0L } ?: return false
        val pending = queue.take(clock()) ?: return false
        val event = pending.takeIf { it.event.name in names }?.sealed()?.event?.takeIf(::heard)
        if (event == null) {
            queue.handled()
        } else if (!ModLine.write(stream, event.message())) {
            queue.dropWrite()
        }
        return true
    }
}
