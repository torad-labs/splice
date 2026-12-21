package splice.mods.run

import kotlinx.coroutines.channels.Channel
import splice.mods.events.TAGGED_REQUEST
import splice.mods.handover.ModDelivery
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder

private const val EVENT_CAPACITY = 2048 // why: a slow mod keeps a bounded prefix
private const val EDGE_RESERVE = 512 // why: stream floods must not consume room for session and turn edges

internal class ModDrops {
    private val events = ConcurrentHashMap<String, LongAdder>()
    private val transport = LongAdder()
    private val log = LongAdder()

    public fun event(name: String) { events.computeIfAbsent(name) { LongAdder() }.increment() }
    public fun transport(count: Long = 1) { transport.add(count) }
    public fun log(count: Long = 1) { log.add(count) }
    public fun byEvent(): Map<String, Long> = events.mapValues { it.value.sum() }.filterValues { it > 0 }
    public fun transportCount(): Long = transport.sum()
    public fun logCount(): Long = log.sum()
}

internal class ModHandoverLoss {
    private val missed = AtomicLong()
    public val count: Long get() = missed.get()

    public fun add(count: Long = 1) {
        missed.addAndGet(count)
    }
}

internal class ModQueue(private val drops: ModDrops, private val transferLoss: ModHandoverLoss?) {
    private val events = Channel<ModDelivery>(EVENT_CAPACITY)
    private var transferred = false
    private var lostWrite = false

    @Volatile private var closed = false

    @Volatile var subscriptions: Set<String>? = null

    private val used = AtomicInteger()
    private val inFlight = AtomicReference<Flight?>()
    private val highVolume = setOf("stream.event", "request.send", "response.receive", TAGGED_REQUEST)

    public val pending: Boolean get() = used.get() != 0
    public val writingSince: Long get() = inFlight.get()?.at ?: 0

    /** Only an atomic reservation and a trySend: no lock, serialization or I/O on the producer. */
    public fun offer(delivery: ModDelivery): Boolean {
        val name = delivery.event.name
        val bound = if (name in highVolume) EVENT_CAPACITY - EDGE_RESERVE else EVENT_CAPACITY
        val reserved = used.getAndUpdate { if (it < bound) it + 1 else it } < bound
        val sent = if (reserved) events.trySend(delivery) else null
        if (sent?.isSuccess == true) return true
        if (reserved) used.decrementAndGet()
        if (sent?.isClosed == true || closed) return false
        drop(delivery)
        return true
    }

    @Synchronized
    public fun take(at: Long): ModDelivery? {
        if (transferred) return null
        return poll()?.also { inFlight.set(Flight(it, at)) }
    }

    @Synchronized
    public fun handOver(): List<ModDelivery> {
        transferred = true
        closeOffers()
        return buildList {
            while (true) add(poll() ?: break)
        }
    }

    private fun poll(): ModDelivery? = events.tryReceive().getOrNull()?.also { used.decrementAndGet() }

    public fun handled() { inFlight.getAndSet(null)?.delivery?.event?.done() }

    public fun subscribes(name: String): Boolean = subscriptions?.contains(name) != false

    public fun drop(delivery: ModDelivery) {
        delivery.event.done()
        if (!subscribes(delivery.event.name)) return
        drops.event(delivery.event.name)
        if (delivery.received) transferLoss?.add()
    }

    @Synchronized
    public fun dropWrite() {
        val delivery = inFlight.getAndSet(null)?.delivery ?: return
        drop(delivery)
        if (transferred) lostWrite = true
    }

    /** The handover has fenced new writes. A remaining unacknowledged write is a loss at this deadline. */
    @Synchronized
    public fun handoverLoss(): Long {
        dropWrite()
        return if (lostWrite) 1L else 0L
    }

    @Synchronized
    public fun close() {
        closeOffers()
        dropWrite()
        while (true) drop(poll() ?: break)
    }

    private data class Flight(val delivery: ModDelivery, val at: Long)

    private fun closeOffers() {
        events.close()
        closed = true
    }
}
