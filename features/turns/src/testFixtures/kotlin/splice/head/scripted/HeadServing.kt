// NEW: gateway-only, slice a. The two ways a scripted head's provider is served. The gateway's way is what every
// scripted head is built on: a ProviderRuntime behind the fixture's own door (ScriptedDoor), with no HeadServer
// anywhere. The listener's way is a head's own port, kept for the tests of what only a per-head listener does
// (ScriptedHeads.listeners); it is deleted with the listener.
package splice.head.scripted

import splice.core.head.HeldTurnReading
import splice.head.HeadServer
import splice.head.ProviderRuntime
import splice.head.awaitListening

/** What a [ScriptedHead] asks of whatever serves its provider. */
internal interface HeadServing {
    /** The port a client reaches the provider's turns on. */
    val port: Int

    /** The turns held until their cause lifts, as status reads them. */
    fun heldTurns(): List<HeldTurnReading>

    suspend fun start()

    /** Whether the provider is restarted alone at all. Where it is not, a restart is the daemon's: this serving stops
     *  and the next daemon's is built in its place (ScriptedHead.restart). */
    val restartsInPlace: Boolean

    /** Restarts the provider alone, where [restartsInPlace]. */
    suspend fun restart()

    suspend fun stop()
}

/** A provider the gateway serves: its runtime, and the door its turns arrive through. */
internal class GatewayServing(private val runtime: ProviderRuntime, private val door: ScriptedDoor) : HeadServing {
    override val port: Int get() = door.port

    /** What the control plane reads of a provider the gateway serves (ProviderRuntime.head). */
    override fun heldTurns(): List<HeldTurnReading> = runtime.head.heldTurns()

    override suspend fun start() {
        runtime.open()
        door.start()
        awaitListening(door.port)
    }

    /** The gateway never restarts one provider in place (ProviderRuntime.head's restart is no act): its runtime
     *  carries every session's turns, and only the daemon's own restart ends them. */
    override val restartsInPlace: Boolean get() = false

    override suspend fun restart(): Unit = error("a provider the gateway serves is not restarted in place")

    /** As the daemon stops: the runtime first, which cuts what still runs and writes its books, then the listener. */
    override suspend fun stop() {
        try {
            runtime.stop()
        } finally {
            door.stop()
        }
    }
}

/** A head on a port of its own. */
internal class ListenerServing(private val server: HeadServer) : HeadServing {
    override val port: Int get() = server.port

    override fun heldTurns(): List<HeldTurnReading> = server.heldTurns()

    override suspend fun start() {
        server.start()
        awaitListening(server.port)
    }

    override val restartsInPlace: Boolean get() = true

    override suspend fun restart() {
        server.restart()
        awaitListening(server.port)
    }

    override suspend fun stop(): Unit = server.stop()
}
