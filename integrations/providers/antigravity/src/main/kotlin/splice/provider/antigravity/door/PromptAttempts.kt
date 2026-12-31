package splice.provider.antigravity.door

/** One allowance per user prompt, shared by all its ACP requests and Desktop tool callbacks.
 * A page carries new input. A transport retry and a model repair both repeat work. */
internal class PromptAttempts(private val correction: Boolean = false) {
    private var continuations = 0
    private var pages = 0
    private var unmeasured = 0
    private var prior: PromptCounts? = null
    var retries = 0
        private set
    val canRecover: Boolean get() = retries + continuations < MAX_RECOVERIES

    fun advance(previous: PromptCounts?, reason: PromptReason) {
        if (previous?.input == null) unmeasured++
        prior = combine(prior, previous)
        when (reason) {
            PromptReason.RATE_LIMIT -> retries++
            PromptReason.CONTINUATION -> continuations++
            PromptReason.PAGE -> pages++
        }
    }

    // An update is cumulative within one session/prompt. Sum only across distinct submissions.
    fun summary(last: PromptCounts?): String {
        val counts = combine(prior, last)
        val missing = unmeasured + if (last?.input == null) 1 else 0
        return "[antigravity] door usage input=${counts?.input} output=${counts?.output} " +
            "read=${counts?.read} write=${counts?.write} prompts=${1 + retries + continuations + pages} " +
            "retries=$retries continuations=$continuations pages=$pages correction=$correction unmeasured=$missing\n"
    }

    private fun combine(a: PromptCounts?, b: PromptCounts?): PromptCounts? {
        if (a == null) return b
        if (b == null) return a
        return PromptCounts(
            sum(a.input, b.input),
            sum(a.output, b.output),
            sum(a.read, b.read),
            sum(a.write, b.write),
            null,
        )
    }

    private fun sum(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        Long.MAX_VALUE - a < b -> null
        else -> a + b
    }
}

internal enum class PromptReason { RATE_LIMIT, CONTINUATION, PAGE }

// why: keep the existing three recovery opportunities even when failure types alternate.
private const val MAX_RECOVERIES = 3
