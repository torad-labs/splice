// NEW: share repeated descriptions in the single lossless perf-row cache, never a second row copy.
package splice.usage.sources

/** Preserve every field while sharing only repeated descriptions in the source-owned bounded pool. */
internal class PerfTurnsRetention : PerfLineKeep {
    override fun keep(line: PerfCachedLine, names: PerfFieldNames): PerfCachedLine {
        val row = line.row ?: return line
        var textBytes = 0L
        fun share(value: String?): String? = value?.let {
            val shared = names.share(it)
            if (!names.contains(it)) textBytes += PERF_STRING_OVERHEAD_BYTES + it.length * PERF_CHAR_BYTES
            shared
        }
        // Text of a row's own is not interned, so one-off values cannot crowd the repeated descriptions out.
        listOf(
            row.turn,
            row.turnId,
            row.facts.providerMessage,
            row.transcript.responseMessageId,
            row.transcript.messagesHash,
            row.transcript.door,
            row.transcript.held.on,
            row.transcript.held.skipped,
            row.transcript.held.failed,
            row.transcript.workedFor,
            row.transcript.agent.id,
            row.transcript.agent.parent,
        ).forEach {
            if (it != null) textBytes += PERF_STRING_OVERHEAD_BYTES + it.length * PERF_CHAR_BYTES
        }
        return line.copy(
            row = row.copy(
                outcome = requireNotNull(share(row.outcome)),
                cause = share(row.cause),
                facts = row.facts.copy(
                    model = share(row.facts.model),
                    session = share(row.facts.session),
                    account = share(row.facts.account),
                ),
                transcript = row.transcript.copy(sessionId = share(row.transcript.sessionId)),
            ),
            retention = PerfRetention(textBytes = textBytes),
        )
    }
}
