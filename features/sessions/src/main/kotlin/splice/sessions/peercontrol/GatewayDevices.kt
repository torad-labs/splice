// NEW: peers through the gateway. What a gateway knows of its owner's other machines, which are its devices: the
// sessions each one last published, and the one connection each holds to it while its daemon is up. A device is here
// while it holds that connection and has been heard from lately, and away otherwise; its sessions stay listed while it
// is away, as not alive, so a message for one of them is answered as unavailable and not as unknown. A device whose
// key is no longer live is forgotten: its connection ends and its sessions leave the list.
//
// A machine that goes to sleep closes nothing, so a held connection alone would show it here for as long as the
// network takes to give up on it. A device publishes its sessions every few seconds while it is up, and a device that
// has said nothing for [DEVICE_QUIET_MS] is away, whatever its connection looks like.
//
// Nothing here is written to disk: a gateway that restarts learns each device again when it connects and publishes.
package splice.sessions.peercontrol

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.JsonObject
import splice.core.server.GatewayPeerStream
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.share.client.RemotePeer

/** The devices of one gateway, by the name on each one's key. [deliveries] is told of each device whose connection
 *  ended, since what was on its way to it may or may not have arrived. */
internal class GatewayDevices(
    private val deliveries: GatewayDeliveries,
    private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    private val lock = Any()
    private val devices = LinkedHashMap<String, Device>()

    /** The devices that held a live key when the keys were last read. */
    @Volatile
    private var live: Set<String> = emptySet()

    /** One device: when it was last heard from, what it last published, and the connection it holds now. */
    private data class Device(
        val heardAt: Long,
        val sessions: List<RemotePeer> = emptyList(),
        val held: HeldStream? = null,
    )

    /** [device]'s sessions are now [sessions], in place of what it published before. */
    fun publish(device: String, sessions: List<RemotePeer>) {
        synchronized(lock) { devices[device] = heard(device).copy(sessions = sessions) }
    }

    /** Opens [device]'s connection. It holds one: the connection it held before, if any, ends. */
    fun open(device: String): GatewayPeerStream {
        val opened = HeldStream(device)
        val before = synchronized(lock) {
            val known = heard(device)
            devices[device] = known.copy(held = opened)
            known.held
        }
        before?.end()
        return opened
    }

    /** Only [live], the devices whose keys are live now, are kept: any other is forgotten, and its connection ends. */
    fun keep(live: Set<String>) {
        this.live = live
        val gone = synchronized(lock) {
            val dropped = devices.filterKeys { it !in live }
            dropped.keys.forEach(devices::remove)
            dropped.values.mapNotNull { it.held }
        }
        gone.forEach { it.end() }
    }

    /** Every device's sessions, each alive only while its device is here. */
    fun sessions(): List<RemotePeer> {
        quiet().forEach { it.end() }
        return synchronized(lock) {
            devices.values.flatMap { device ->
                val here = device.held != null
                device.sessions.map { it.copy(alive = here && it.alive) }
            }
        }
    }

    /** Hands [frame] to the connection [device] holds, and says whether it took it. Nothing is kept for a device
     *  that holds none. */
    fun hand(device: String, frame: JsonObject): Handed {
        quiet().forEach { it.end() }
        val held = synchronized(lock) { devices[device]?.held }
        return when {
            held != null -> if (held.offer(frame)) Handed.TAKEN else Handed.NOT_READING
            device in live -> Handed.AWAY
            else -> Handed.UNKNOWN
        }
    }

    /** [device] as heard from now, what it published and holds unchanged. Called under [lock]. */
    private fun heard(device: String): Device {
        val now = clock()
        return devices[device]?.copy(heardAt = now) ?: Device(now)
    }

    /** The connections of the devices that have said nothing for [DEVICE_QUIET_MS], which are theirs no more. */
    private fun quiet(): List<HeldStream> = synchronized(lock) {
        val now = clock()
        devices.values.filter { now - it.heardAt >= DEVICE_QUIET_MS }.mapNotNull { it.held }
    }

    /** [stream] ended: its device is away, unless it has opened another since. */
    private fun ended(stream: HeldStream) {
        synchronized(lock) {
            val device = devices[stream.device]
            if (device?.held === stream) devices[stream.device] = device.copy(held = null)
        }
    }

    /** One device's connection: what is on its way to it, until the device hangs up, opens another, goes quiet or is
     *  forgotten. */
    private inner class HeldStream(val device: String) : GatewayPeerStream {
        private val outgoing = Channel<JsonObject>(STREAM_PENDING)

        override val frames: ReceiveChannel<JsonObject> get() = outgoing

        override fun close() {
            end()
        }

        /** Whether [frame] is on its way: false once the queue is full or the connection has ended. */
        fun offer(frame: JsonObject): Boolean = outgoing.trySend(frame).isSuccess

        fun end() {
            ended(this)
            if (outgoing.close()) deliveries.lost(device)
        }
    }
}

// why: a device publishes every ten seconds while it is up. Three missed in a row, and the rest of a fourth, is a
// machine that is asleep or off the network, not one that was slow once.
private const val DEVICE_QUIET_MS = 45_000L

// why: what may wait for one device's connection to take it. A device reads each message as it arrives, so a full
// queue is a device that stopped reading, and the next message for it is answered instead of waiting.
private const val STREAM_PENDING = 64
