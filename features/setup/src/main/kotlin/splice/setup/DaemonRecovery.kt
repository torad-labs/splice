package splice.setup

import splice.core.client.ClientVersionParser
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlReply
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonRestart
import splice.daemonclient.LocalDaemon
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading

/** A control write using the key read for this attempt, including after an owner handover. */
public fun interface ControlWrite {
    public operator fun invoke(key: String): PostReading
}

/** A failed connection precedes the write. A bare 404 can be an old control plane, but never
 * authorizes a restart by itself. A lost reply or an application error is not replayable. */
public class DaemonRecovery(private val daemon: DaemonUp, private val restart: DaemonRestart) {
    private val health = DaemonHealth()

    internal fun ensure(port: Int): Boolean = daemon.ensure(port) || (older(port) && restart())

    private fun older(port: Int): Boolean {
        val versions = ClientVersionParser()
        val serving = versions.parse(health.healthView(port)?.version) ?: return false
        val wanted = versions.parse(health.cliVersion()) ?: return false
        return serving < wanted
    }

    internal fun refresh(port: Int, reply: ControlReply): Boolean =
        reply.status == HttpStatus.NOT_FOUND && reply.body.isBlank() && older(port) && restart()

    private fun initial(local: LocalDaemon, port: Int, send: ControlWrite): PostReading? =
        when (val key = local.mgmtKey()) {
            is MgmtKeyRead.Present -> send(key.key)
            is MgmtKeyRead.Unreadable -> null
            MgmtKeyRead.Absent -> PostReading.NotConnected.takeUnless { health.controlPortBound(port) }
        }

    /** At most one recovery, on the original port. Never manufacture or replace an unreadable key. */
    public fun write(local: LocalDaemon, port: Int, send: ControlWrite): PostReading? {
        val first = initial(local, port, send) ?: return null
        if (local.controlPort() != port) return first
        val ready = when (first) {
            is PostReading.Answered -> refresh(port, first.reply)
            PostReading.NotConnected -> ensure(port)
            PostReading.CutAfterSending -> false
        }
        if (!ready || local.controlPort() != port) return first
        return local.key()?.let { send(it) }
    }
}
