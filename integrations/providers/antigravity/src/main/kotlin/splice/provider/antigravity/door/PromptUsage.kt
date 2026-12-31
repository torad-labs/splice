// One ACP prompt can run many generations, even across multiple Desktop HTTP requests.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** agy reports counters accumulated since session/prompt. Input here includes cache, as in core Usage. */
internal data class PromptCounts(
    val input: Long?,
    val output: Long?,
    val read: Long?,
    val write: Long?,
    val total: Long?,
) {
    fun applyTo(end: DoorAgyTurnResult.Completed): DoorAgyTurnResult.Completed = end.copy(
        inputTokens = input ?: end.inputTokens,
        outputTokens = output ?: end.outputTokens,
        measuredInput = input != null,
        measuredOutput = output != null,
        cachedReadTokens = read,
        cachedWriteTokens = write,
    )

    /** Only an exact partition of the reported live context identifies a single generation. */
    fun generationSince(before: PromptCounts, used: Long): PromptCounts? {
        if (delta(total, before.total) != used) return null
        val prompt = delta(input, before.input) ?: return null
        val generated = delta(output, before.output)
        if (generated == null || used - generated != prompt) return null
        val hits = delta(read, before.read) ?: return null
        val writes = delta(write, before.write)
        return if (writes == null || prompt - hits < writes) {
            null
        } else {
            PromptCounts(prompt, generated, hits, writes, used)
        }
    }

    private fun delta(now: Long?, then: Long?): Long? =
        if (now == null || then == null) null else (now - then).takeIf { it >= 0 }
}

internal class PromptCounterDecoder {
    fun read(usage: JsonObject?): PromptCounts {
        fun count(vararg keys: String): Long? = JsonScalars.firstLong(usage, *keys)?.takeIf { it >= 0 }
        val input = count("inputTokens", "input_tokens")
        val output = count("outputTokens", "output_tokens")
        val read = count("cachedReadTokens", "cacheReadInputTokens", "cache_read_input_tokens")
        val write = count("cachedWriteTokens", "cacheCreationInputTokens", "cache_creation_input_tokens")
        val total = count("totalTokens", "total_tokens")
        // Peers that report inclusive input identify it with their total. agy normally reports fresh input.
        val context = when {
            input == null -> null
            output != null && total != null && total - output == input -> input
            else -> plusCount(plusCount(input, read), write)
        }
        return PromptCounts(context, output, read, write, total)
    }

    private fun plusCount(previous: Long?, amount: Long?): Long? = when {
        previous == null || amount == null -> previous
        amount > Long.MAX_VALUE - previous -> null
        else -> previous + amount
    }
}

/** Lives only on the active prompt. A tool result resumes its counters. A new prompt starts at zero. */
internal class PromptUsage {
    private val decoder = PromptCounterDecoder()
    var context = 0L
        private set
    private var counters = PromptCounts(0, 0, 0, 0, 0)
    private var latest: PromptCounts? = null
    var observed: PromptCounts? = null
        private set

    fun finish(result: DoorAgyTurnResult.Completed) {
        finish(
            result.inputTokens.takeIf { result.measuredInput },
            result.outputTokens.takeIf { result.measuredOutput },
            result.cachedReadTokens,
            result.cachedWriteTokens,
        )
    }

    /** Cancellation can have terminal counters even when it does not yield a completed answer. */
    fun finishDrain(usage: JsonObject?) {
        val end = decoder.read(usage ?: return)
        finish(end.input, end.output, end.read, end.write)
    }

    private fun finish(input: Long?, output: Long?, read: Long?, write: Long?) {
        val before = observed
        observed = PromptCounts(
            input ?: before?.input,
            output ?: before?.output,
            read ?: before?.read,
            write ?: before?.write,
            null,
        )
    }

    fun observe(update: JsonObject, used: Long?) {
        if (used == null || used <= 0) return
        val meta = update["_meta"] as? JsonObject
        val agy = meta?.get("antigravity") as? JsonObject
        val next = decoder.read(agy?.get("turnUsage") as? JsonObject)
        if (next.total != null && next.total <= (counters.total ?: 0)) return
        if (next.input != null) observed = next
        context = used
        latest = next.generationSince(counters, used)
        if (next.total != null) counters = next
    }

    /** Keep the provider totals for accounting. Only Desktop needs the context of the last generation. */
    fun forClient(end: DoorAgyTurnResult.Completed): DoorAgyTurnResult.Completed {
        val generation = latest ?: return end
        if (!end.hasToolUse && counters.applyTo(end) != end) return end
        latest = null
        return generation.applyTo(end)
    }
}
