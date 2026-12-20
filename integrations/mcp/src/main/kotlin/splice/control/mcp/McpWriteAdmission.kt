// NEW: split from McpChildWriter — atomic retained-byte and request-mapping admission.
package splice.control.mcp

import splice.control.mcp.observation.McpPerfInvocation

internal fun interface McpWriteTargetAcceptance {
    operator fun invoke(target: McpWriteTarget): Boolean
}

/** Atomically reserves retained wire bytes and the client request mapping before a write is encoded. */
internal class McpWriteAdmission<L : Any>(
    private val lock: L,
    private val requests: MutableMap<Long, McpWriteTarget>,
    private val inFlight: MutableSet<McpWrite>,
    private val accepting: McpWriteTargetAcceptance,
) {
    private var retainedBytes = 0L

    fun reserve(
        target: McpWriteTarget,
        bytes: Long,
        requestId: Long?,
        serverRequestId: Long?,
        observations: McpPerfInvocation? = null,
    ): McpWrite? = synchronized(lock) {
        val requestRoom = requestId == null || requests.size < WRITE_QUEUE_CAPACITY
        val byteRoom = bytes <= MAX_QUEUED_WRITE_BYTES && retainedBytes <= MAX_QUEUED_WRITE_BYTES - bytes
        val room = requestRoom && byteRoom
        if (!accepting(target) || !room) {
            null
        } else {
            McpWrite(target, bytes, requestId, serverRequestId, observations).also { delivery ->
                requestId?.let { requests[it] = target }
                inFlight += delivery
                retainedBytes += bytes
            }
        }
    }

    /** Claims one terminal result while holding the same accounting lock that owns its retained bytes. */
    fun claimTerminal(delivery: McpWrite): Boolean = synchronized(lock) {
        if (delivery.terminal) false else true.also { delivery.terminal = true }
    }

    /** The caller holds [lock], so release stays atomic with terminal request cleanup. */
    fun release(delivery: McpWrite) {
        inFlight.remove(delivery)
        retainedBytes -= delivery.bytes
    }
}
