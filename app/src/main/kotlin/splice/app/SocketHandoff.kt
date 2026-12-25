// NEW: the daemon's reading of a socket manager's hand-off. Under systemd socket activation the manager holds splice's
// listening ports, so a client that connects while the daemon restarts waits in the kernel's accept queue and is
// answered by the next daemon instead of being refused. This turns LISTEN_PID / LISTEN_FDS / LISTEN_FDNAMES into the
// listeners the control plane and each head serve on, or into a refusal listing every reason before anything binds.
package splice.app

import splice.app.control.ControlListen
import splice.core.listen.InheritedPlan
import splice.core.listen.InheritedSockets
import splice.core.listen.ListenerNames
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.http.listen.AdoptedBootstrap
import splice.http.listen.AdoptedListeners
import splice.http.listen.Adoption
import splice.http.listen.DescriptorAdoption
import splice.http.listen.ExpectedEndpoint

internal sealed class Handoff {
    /** A hand-off this daemon serves on. */
    sealed class Accepted : Handoff() {
        /** The checked hand-off as serving ownership. */
        fun serving(log: LogSink): AdoptedServing = when (this) {
            Nothing -> AdoptedServing()
            is Adopted -> {
                log("[daemon] $summary\n")
                AdoptedServing(listeners)
            }
        }
    }

    /** Nothing was handed over: every listener binds its own port, exactly as without a manager. */
    data object Nothing : Accepted()

    data class Adopted(val listeners: AdoptedListeners, val summary: String) : Accepted()

    /** A hand-off no daemon can serve on: one started with it exits before anything binds. */
    data class Refused(val reasons: List<String>) : Handoff() {
        /** Every reason, one to a line. */
        fun listed(): String = reasons.joinToString("\n") { reason -> "  - $reason" }
    }
}

internal enum class SocketMode { System, Container }

internal class SocketHandoff(
    private val env: EnvReader,
    private val pid: Long = ProcessHandle.current().pid(),
    private val adoption: DescriptorAdoption = DescriptorAdoption(),
) {
    private val names = ListenerNames()

    fun resolve(topology: Topology, controlPort: Int, contract: SocketMode = SocketMode.System): Handoff {
        val endpoints = linkedMapOf(names.control to ExpectedEndpoint(controlPort))
        topology.heads.forEach { (key, head) -> endpoints[names.head(key)] = ExpectedEndpoint(head.port) }
        topology.server.address?.let { address ->
            endpoints[names.server] = ExpectedEndpoint(address.port, address.host, allowNonLoopback = true)
        }
        val plan = InheritedSockets(pid).plan(env, endpoints.keys)
        if (contract == SocketMode.Container) {
            val findings = containerFindings(plan, endpoints.keys)
            if (findings.isNotEmpty()) return Handoff.Refused(findings)
        }
        return resolvePlan(plan, endpoints, contract)
    }

    private fun containerFindings(plan: InheritedPlan, expected: Set<String>): List<String> = when (plan) {
        InheritedPlan.None -> listOf("missing: container socket owner did not pass named sockets")
        is InheritedPlan.Refuse -> plan.reasons
        is InheritedPlan.Adopt -> buildList {
            if (names.server !in expected) add("missing: container socket owner requires [server] listen")
            (expected - plan.fds.keys).forEach { add("missing: container socket owner did not pass '$it'") }
            addAll(plan.left)
        }
    }

    private fun resolvePlan(
        plan: InheritedPlan,
        endpoints: Map<String, ExpectedEndpoint>,
        contract: SocketMode,
    ): Handoff = when (plan) {
        InheritedPlan.None -> Handoff.Nothing
        is InheritedPlan.Refuse -> Handoff.Refused(plan.reasons)
        is InheritedPlan.Adopt -> when (val result = adoption.adoptEndpoints(plan.fds, endpoints)) {
            is Adoption.Refused -> Handoff.Refused(result.reasons)
            is Adoption.Ready -> accepted(plan, endpoints.size, result, contract)
        }
    }

    private fun accepted(
        plan: InheritedPlan.Adopt,
        expectedCount: Int,
        result: Adoption.Ready,
        contract: SocketMode,
    ): Handoff {
        if (contract == SocketMode.Container && result.left.isNotEmpty()) return Handoff.Refused(result.left)
        val served = plan.fds.size - result.left.size
        val left = (plan.left + result.left).joinToString("") { "; left: $it" }
        val listeners = when (contract) {
            SocketMode.Container -> result.listeners.withCheckedRetirement()
            SocketMode.System -> result.listeners
        }
        return Handoff.Adopted(
            listeners,
            "socket-activation: inherited=$served self-bound=${expectedCount - served}$left",
        )
    }
}

/**
 * Which listener serves on which handed-over socket, and the one place in the daemon that knows adoption exists: the
 * control plane, the head factory, the team server and Daemon itself read their listener from here and never name a
 * socket type, so none of them gains a dependency on the listen packages (concentration). Built with no
 * listeners — the default — every listener binds its own port, which is every start without a socket manager.
 */
internal class AdoptedServing(private val listeners: AdoptedListeners? = null) {
    private val names = ListenerNames()

    /** The control port, with the socket a manager already holds for it when the hand-off named one. */
    fun control(port: Int): ControlListen = ControlListen(port, socketFor(names.control))

    /** Head [key]'s socket, or null when the hand-off named none and the head binds its own port. */
    fun head(key: String): AdoptedBootstrap? = socketFor(names.head(key))

    /** The team server's socket, or null when the hand-off named none and it binds its own address. */
    fun server(): AdoptedBootstrap? = socketFor(names.server)

    fun requireDetached() = checkNotNull(listeners).requireDetached()

    private fun socketFor(name: String): AdoptedBootstrap? =
        listeners?.takeIf { it.has(name) }?.bootstrapFor(name)
}
