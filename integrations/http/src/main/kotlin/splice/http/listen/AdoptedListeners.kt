// NEW: listening sockets a socket manager (systemd) opened and handed this process, turned into Netty server channels
// so a head or the control plane serves on a port that stays open across the daemon's restart. The manager holds the
// listening socket, so a client that connects while the daemon is down waits in the kernel's accept queue and is
// answered by the next daemon instead of being refused.
//
// EVERY LINE HERE IS PUBLIC NETTY API, and that is the point: the first version reached into sun.nio.ch for a channel
// over an inherited descriptor, which the no-reflection wall refuses. The native epoll transport has a public
// constructor for exactly this, and the two things it cannot do by itself are handled by one parent-channel handler
// (see [InheritedSocketHandler]). Validation comes first: a descriptor is wrapped only once it is known to be a
// listening loopback socket on the port the boot parse resolved for that listener.
package splice.http.listen

import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.ChannelFactory
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.ServerChannel
import io.netty.channel.epoll.Epoll
import io.netty.channel.epoll.EpollServerSocketChannel
import java.net.SocketAddress

/** What a socket manager handed over, once it has been checked, or why it was refused. */
public sealed class Adoption {
    /** [left] names each descriptor left with the manager, unserved, so its listener binds its own port. */
    public data class Ready(val listeners: AdoptedListeners, val left: List<String> = emptyList()) : Adoption()

    public data class Refused(val reasons: List<String>) : Adoption()
}

/** Everything an engine needs to serve on a socket it did not open, applied inside Ktor's `configureBootstrap`. */
public fun interface AdoptedBootstrap {
    public fun applyTo(bootstrap: ServerBootstrap)

    /** Stops accepting on the socket this bootstrap serves, keeping every connection already accepted. The descriptor
     *  stays open and listening, so a client that connects after this waits in the kernel's accept queue for the next
     *  engine over it. Nothing to pause for a bootstrap that holds no channel. */
    public fun pauseAccepting() {}

    /** Whether retiring this worker also transfers exclusive ownership of mutable daemon state. */
    public val checkedRetirement: Boolean get() = false
}

/**
 * The adopted listeners by name. The descriptors outlive every engine built over them: a head restarted from the
 * control plane serves on the same socket, because the manager still holds it and a second bind would be refused.
 */
public class AdoptedListeners internal constructor(
    private val fds: Map<String, Int>,
    private val retirement: ListenerRetirement? = null,
) {
    // NO EVENT LOOP GROUP IS SET HERE, and that is deliberate: the engine keeps the groups it builds itself. Measured
    // 2026-10-10: handing one shared epoll group to the engine as its parent and child group failed the SECOND
    // engine over the same descriptor inside register, and left the manager socket reading `Bad file descriptor`;
    // with the groups left alone the descriptor is still listening after a stop and the next engine serves on it.
    // Ktor picks the epoll transport for its own groups whenever the native library is loadable, which adoption
    // already requires one line below (refused as `native_unavailable`), so an epoll channel registers on them.

    public fun has(name: String): Boolean = name in fds

    /** The bootstrap setup for [name]'s descriptor. Call it per engine start; each start gets its own channel. */
    public fun bootstrapFor(name: String): AdoptedBootstrap {
        val fd = fds.getValue(name)
        return AdoptedServer(fd, retirement)
    }

    /** Container workers prove retirement before allowing another process to serve on these descriptors. */
    public fun withCheckedRetirement(): AdoptedListeners = AdoptedListeners(fds, ListenerRetirement(fds))

    /** Fails unless the worker detached every inherited listener from its event loops. */
    public fun requireDetached(): Unit = checkNotNull(retirement).requireDetached()
}

/**
 * The two things an already-listening socket needs from its engine, both measured against a live systemd hand-off:
 *  - BIND is completed here and never propagated. The socket is bound and listening before this process started, so a
 *    second bind fails outright; the channel is active from the moment it registers, so it is already serving.
 *  - CLOSE becomes a DEREGISTER. The socket is the manager's, not this engine's: deregistering takes the descriptor
 *    out of the epoll set and leaves it listening, so the next engine over it registers cleanly. Closing it would
 *    leave the manager's port unanswered until the whole daemon restarted, and completing the close without
 *    deregistering fails the next start with `epoll_ctl: File exists`.
 */
private class InheritedSocketHandler(private val retirement: ListenerRetirement?) : ChannelOutboundHandlerAdapter() {
    override fun bind(ctx: ChannelHandlerContext, localAddress: SocketAddress, promise: ChannelPromise) {
        promise.setSuccess()
    }

    override fun close(ctx: ChannelHandlerContext, promise: ChannelPromise) {
        retirement?.track(promise)
        ctx.deregister(promise)
    }
}

/** One adopted descriptor, served by one engine at a time; the channel of the engine now serving is what a pause acts on. */
private class AdoptedServer(
    private val fd: Int,
    private val retirement: ListenerRetirement?,
) : AdoptedBootstrap {
    override val checkedRetirement: Boolean get() = retirement != null

    @Volatile
    private var serving: ServerChannel? = null

    override fun applyTo(bootstrap: ServerBootstrap) {
        bootstrap
            .channelFactory(ChannelFactory<ServerChannel> { EpollServerSocketChannel(fd).also { serving = it } })
            .handler(InheritedSocketHandler(retirement))
    }

    /** Waits for the deregister to land: it runs on the channel's event loop, and a connection that arrives before it
     *  completes would still be accepted by the engine that is meant to be draining. Idempotent when paused again. */
    override fun pauseAccepting() {
        val detached = serving?.takeIf { it.isRegistered }?.deregister() ?: return
        if (retirement == null) detached.awaitUninterruptibly(PAUSE_WAIT_MS) else retirement.await(detached)
    }
}

public class DescriptorAdoption {
    private val validation: EndpointValidation = EndpointValidation(ProcDescriptors())

    /**
     * [fds] is listener name to descriptor number and [ports] is listener name to the loopback port the boot parse
     * resolved for it. Every defect is listed at once, and no descriptor is wrapped unless all of them pass. A
     * loopback socket on a port other than the resolved one is no defect: it is left with the manager, and its
     * listener binds its own port.
     */
    public fun adopt(fds: Map<String, Int>, ports: Map<String, Int>): Adoption =
        adoptEndpoints(fds, ports.mapValues { ExpectedEndpoint(it.value) })

    /**
     * [fds] is listener name to descriptor number and [expected] is listener name to its expected endpoint (loopback
     * for `control` and `head-*`, or the configured `[server] listen` host and port with non-loopback allowed for
     * `server`). Every defect is listed at once, and no descriptor is wrapped unless all of them pass.
     */
    public fun adoptEndpoints(fds: Map<String, Int>, expected: Map<String, ExpectedEndpoint>): Adoption {
        val reasons = mutableListOf<String>()
        if (!Epoll.isAvailable()) reasons += nativeUnavailable()
        val checked = validation.validate(fds, expected)
        reasons += checked.reasons
        if (reasons.isNotEmpty()) return Adoption.Refused(reasons)
        return Adoption.Ready(AdoptedListeners(fds - checked.left.keys), checked.left.values.toList())
    }

    /**
     * Null when the native transport loaded and a hand-off can be served on this machine; otherwise the reason it
     * cannot, in the same words a refused boot would use. A manager asks BEFORE it stops the running daemon, since
     * `adopt_inherited` only says this jar implements adoption, never that the library is loadable here (2026-10-10).
     */
    public fun nativeUnavailableCause(): String? = if (Epoll.isAvailable()) null else nativeUnavailable()

    /** Named the way a boot finding is: what is missing, and what to do about it. */
    private fun nativeUnavailable(): String {
        val cause = Epoll.unavailabilityCause()?.toString()?.lineSequence()?.firstOrNull().orEmpty()
        return "native_unavailable: the netty epoll transport did not load ($cause), and a socket this daemon " +
            "did not open can only be served through it. Install netty-transport-native-epoll for this machine " +
            "(linux-x86_64 or linux-aarch_64), or stop passing descriptors so each listener binds its own port"
    }
}
