// NEW: "what this request does about tools" — wraps ToolPartitioner, decides the declaration-replay
// map, and mints the search controller.
package splice.dialect.responses.tools

import splice.core.wire.AnthropicRequest
import splice.core.wire.ToolDefinition
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.request.BuildOptions
import splice.upstream.ToolNameShortener
import splice.upstream.ToolSearchPolicy

internal class ResponsesToolPlan(
    private val quirks: ResponsesQuirks,
    private val toolNames: ToolNameShortener = ToolNameShortener(),
) {

    private val partitioner = ToolPartitioner(quirks)

    /** Partition FIRST, before the message walk: it is a pure function of (body.tools, policy)
     *  ONLY (ToolSurface.kt header) — the ORIGINAL call site inside build(). */
    internal fun partition(body: AnthropicRequest, opts: BuildOptions): ToolPartition? =
        if (body.tools.isNotEmpty()) partitioner.partitionTools(body, opts) else null

    // ── tools ────────────────────────────────────────────────────────────────

    /** Only client mode needs a gateway search controller. Hosted searches finish inside Meta;
     *  a bare partition (off, below the floor) still returns no controller. */
    internal fun toolSearchControllerFor(partition: ToolPartition?, opts: BuildOptions): ToolSearchPolicy? {
        val policy = quirks.tools.toolSurface
        if (policy == null || policy.mode == ToolSearchMode.HOSTED) return null
        if (partition == null || !partition.deferring) return null
        return ResponsesToolSearchPolicy(
            index = ToolSearchIndex(partition.deferred),
            policy = policy,
            emitStrict = quirks.tools.emitStrict,
            forceStrictFalse = quirks.tools.forceStrictFalse,
            normalizeSchemas = quirks.tools.normalizeToolSchemas,
            decodeReasoningEnvelope = opts.handoff.decode,
            names = toolNames,
        )
    }

    /** The declaration-replay input for CHANGE 2 (cache-prefix stability, 2026-07-25): every
     *  DEFERRED tool, keyed by name. [ResponsesInputTools] declares the ones a ToolUseBlock in the
     *  transcript names. A named tool NOT in this map (eager, or dropped from body.tools since it was
     *  last used) gets no declaration on purpose: eager tools are already declared via tools[] every
     *  turn, and a dropped tool has no schema to declare — the degrade-to-status-quo path
     *  [appendToolUse] documents. */
    internal fun declarationCandidates(partition: ToolPartition?): Map<String, ToolDefinition> {
        if (quirks.tools.toolSurface?.mode == ToolSearchMode.HOSTED) return emptyMap()
        return partition?.deferred.orEmpty().associateBy { it.name }
    }
}
