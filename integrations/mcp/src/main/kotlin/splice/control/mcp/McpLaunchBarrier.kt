package splice.control.mcp

import splice.control.mcp.hosted.HostedServerLifecycle
import splice.core.mcp.McpServerSpec
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Serializes unbounded launch/adoption outside the registry lock, so shutdown cannot pass a late child. */
internal class McpLaunchBarrier : HostedServerLifecycle.LaunchGate {
    private val lock = ReentrantLock()
    private val stops = McpProcessStop()
    private var closed = false
    private val unresolved = mutableSetOf<McpProcessGeneration>()

    override fun launch(
        spec: McpServerSpec,
        launcher: McpProcessLauncher,
        adoption: HostedServerLifecycle.LaunchAdoption,
    ): Process? = lock.withLock {
        if (closed) {
            null
        } else {
            val child = launcher(spec)
            val generation = (launcher as? McpProcessGenerationSource)?.capture(child) ?: stops.capture(child)
            if (adoption.adopt(child, generation)) {
                child
            } else {
                unresolved += stops.stopGenerations(listOf(generation))
                null
            }
        }
    }

    /** Waits through any spawn and adoption, then refuses every later launch before registry shutdown begins. */
    fun close() = lock.withLock {
        closed = true
        val retained = stops.stopGenerations(unresolved.toList())
        unresolved.clear()
        unresolved += retained
    }
}
