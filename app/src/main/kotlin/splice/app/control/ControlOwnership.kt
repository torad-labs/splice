// NEW: who owns the control server from the moment startup builds it. The stop used to find the server only after
// startup had published it, so a stop that arrived between the bind and that publication left a live listener behind
// and released the daemon lock under it. Adoption and close are decided under one lock, so a server is either closed by
// the stop or closed at once by its own adoption: nothing can join after the stop boundary.
package splice.app.control

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.DaemonBoundary
import splice.core.server.GatewayPeers
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.lifecycle.restart.ShutdownDaemon
import splice.share.server.SharePeers
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.NoProjectTags
import splice.usage.perf.ProjectTags

// why: a remote send has a ten-second answer budget. Leave time to resolve and deliver after startup.
private const val PEER_START_GRACE_MS = 3_000L

internal class ControlOwnership(
    private val boundary: DaemonBoundary,
    private val log: LogSink,
    private val shutdownDaemon: ShutdownDaemon,
) {
    private val gate = Any()
    private val ready = CompletableDeferred<Unit>()
    private var closed = false
    private var owned: ControlServer? = null
    private var handOn: ControlHandOn? = null

    /** Capture the adopted listener under the ownership lock; callbacks and I/O run outside it. */
    private fun current(): ControlServer? = synchronized(gate) { owned }

    fun gatherer(key: String) = current()?.gatherer(key)

    fun catalogs() = current()?.catalogs

    fun joined(head: String) { current()?.sessionWake?.joined(head) }

    fun projects(): ProjectTags = current()?.requestProjects?.invoke() ?: NoProjectTags

    fun accountNames(head: String): HeadAccountNames? = current()?.performanceNames?.forHead(head)

    /** Hold the original message only until binding. Dispatch and receipt handling remain outside
     * this timeout, since cancelling a send after dispatch would make its delivery uncertain. */
    suspend fun peers(): SharePeers? {
        if (!ready.isCompleted) withTimeoutOrNull(PEER_START_GRACE_MS) { ready.await() }
        return synchronized(gate) { owned?.takeIf { !closed && it.bound }?.sharePeers }
    }

    /** The peer routes the gateway's keyed listener reaches, held back until binding as [peers] is. */
    suspend fun gatewayPeers(): GatewayPeers? {
        if (!ready.isCompleted) withTimeoutOrNull(PEER_START_GRACE_MS) { ready.await() }
        return synchronized(gate) { owned?.takeIf { !closed && it.bound }?.gatewayPeers }
    }

    /** Takes the control port: [server] is adopted first, then bound. A port another process holds is not a crash: the
     *  daemon says so and asks to exit, and the stop then closes what was adopted. True when the listener is up. */
    suspend fun bind(server: ControlServer, controlPort: Int, handOn: ControlHandOn? = null): Boolean {
        adopt(server, handOn)
        val bound = boundary.runCatchingDaemonBoundary { server.start() }
            .onFailure {
                // "another owns it" is said only of a bind that was tried and failed: start() reads the key before it
                // and starts what rides on the listener after it, and a failure there has no second process to look
                // for. How far the server got is the witness, not the exception's class: Netty's native transport
                // words a taken port as its own error.
                val (said, then) = when {
                    server.bound -> "failed to start on" to "exiting"
                    server.triedToBind -> "could not bind" to "another owns it, exiting"
                    else -> "failed before it opened" to "exiting"
                }
                log(
                    "[daemon] control plane " + said + " :${LogSafe.str(controlPort.toString())} " +
                        "(${LogSafe.str(it.message.orEmpty())}); " + then + "\n",
                )
                shutdownDaemon()
            }
            .isSuccess
        ready.complete(Unit)
        if (bound) log("[daemon] control plane bound :${LogSafe.str(server.listeningPort.toString())}\n")
        return bound
    }

    /** The one registration. Called when startup has built [server] and before it binds, so the stop can reach it from
     *  the moment it can hold a port. After the stop began, [server] is stopped here and startup ends cancelled. */
    private fun adopt(server: ControlServer, handOn: ControlHandOn?) {
        val late = synchronized(gate) {
            if (!closed) {
                owned = server
                this.handOn = handOn
            }
            closed
        }
        if (late) {
            server.stop()
            throw CancellationException("the daemon is stopping, so the control server is not started")
        }
    }

    /** The fence alone: refuses anything adopted after, and leaves what was adopted running. The stop sets it before it
     *  waits on anything, so a stop cut short by its deadline still keeps startup from opening the control port later. */
    fun fence() {
        synchronized(gate) { closed = true }
        ready.complete(Unit)
    }

    /** #525: the first step of a hand-over. What rides on the adopted listener stops and the listener stays up
     *  ([ControlServer.quiet]); nothing is fenced, so the daemon serves until its heads retire. */
    fun quiet() {
        current()?.quiet()
    }

    /** #525: the stop boundary of a hand-over, which the daemon lock waits for. Anything adopted after is refused. A
     *  server on a socket a manager holds only stops taking connections ([ControlHandOn]): its engine's own stop waits
     *  out its grace, and up to its timeout for a call still answering, and an event stream never ends by itself, so
     *  that stop is left to the [close] that follows the lock's release. A server that bound its own port stops whole
     *  here, because the next daemon binds that port. */
    fun leave() {
        val (server, socket) = synchronized(gate) {
            closed = true
            owned to handOn
        }
        if (socket == null) {
            server?.stop()
        } else {
            server?.quiet()
            socket.leave()
        }
    }

    /** The stop boundary: closes what was adopted, and refuses anything adopted after. Safe to call twice. */
    fun close() {
        val server = synchronized(gate) {
            closed = true
            owned
        }
        server?.stop()
    }
}
