// NEW: vendor effort alias tables live on the provider; the responses dialect only calls this seam.
//
// NEW: ReasoningRoom, the output cap a reasoning upstream is sent for a client's max_tokens.
//
// Anthropic's max_tokens counts what the model writes, and a request that budgets no thinking asks for that many tokens
// of answer. The OpenAI-shaped caps (max_tokens, max_completion_tokens, max_output_tokens) count the model's hidden
// reasoning too, and splice asks these upstreams to reason. A small cap sent as the client wrote it is spent before the
// answer starts. Claude Code's auto-mode review opens with a 64-token request for `<block>yes|no`: GPT-6 Luna on
// OpenRouter spent all 64 on reasoning and returned no text (finish_reason length, reasoning_tokens 64), Claude Code
// sent it five times, and only its second stage decided, so every reviewed action cost six upstream calls and about
// 12 s (measured Nov 29, 2026). The cap that goes upstream leaves room to reason first. A cap already at or above the
// room goes as the client wrote it, so no request asks its model for more than it was already taking.
package splice.upstream

/** Maps a configured or aliased effort token onto the vendor's canonical rungs.
 *  A plain interface so a SAM lambda cannot silently drop [fromBudget]. */
public interface EffortVocabulary {
    public fun normalize(raw: String): String?

    public fun fromBudget(budget: Long): String?

    public fun floor(effort: String?): String? = effort
}

/** The output cap sent upstream for a client's cap. */
public class ReasoningRoom {
    /** [clientCap] raised to the room reasoning needs when the request asks the upstream to reason ([reasons]);
     *  [clientCap] as it is otherwise, and when it is no positive cap. */
    public fun cap(clientCap: Long, reasons: Boolean): Long =
        if (reasons && clientCap > 0) maxOf(clientCap, REASONING_ROOM_TOKENS) else clientCap
}

// why: the review's second stage, the same judgement with room, reasoned for 244 and 981 tokens at high effort; 4,096
// holds that several times and is small beside a hosted model's output limit.
private const val REASONING_ROOM_TOKENS = 4_096L
