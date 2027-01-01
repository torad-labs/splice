package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.provider.antigravity.AcpDispatch
import splice.provider.antigravity.AgyLimit

/** Scope the candidate to one ACP prompt. A single HTTP answer can span several prompts. */
internal class PromptBanner {
    private val limit = AgyLimit()
    private var held = ""
    private var opening = true

    val transient: Boolean get() = held == LIMIT_BANNER

    /** Only the warning itself may be delayed. Release a quotation as soon as the next text disambiguates it. */
    fun read(text: String): String {
        if (text.isEmpty()) return ""
        if (opening && limit.possible(held + text)) {
            held += text
            return ""
        }
        val prefix = drain()
        opening = false
        if (text != LIMIT_BANNER) return prefix + text
        held = text
        return prefix
    }

    /** A notice may straddle cancellation. Classify the old chunks without showing them in the new answer. */
    fun discard(acp: AcpDispatch, update: JsonObject, usage: PromptUsage) {
        when (acp.sessionUpdate(update)) {
            "usage_update" -> usage.observe(update, acp.usageUsed(update))
            "agent_message_chunk" -> if (limit.reset(held) == null) read(acp.contentText(update))
        }
    }

    fun drain(): String = held.also { held = "" }

    fun exhausted(result: DoorAgyTurnResult.Completed): DoorAgyTurnResult.Failed? {
        if (result.incomplete) return null
        val reset = limit.reset(held) ?: return null
        return DoorAgyTurnResult.Failed(held.trim(), limited = true, quotaReset = reset)
    }
}

private const val LIMIT_BANNER = "\n⚠ RESOURCE_EXHAUSTED (code 429): Resource has been exhausted (e.g. check quota).\n"
