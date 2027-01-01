package splice.provider.antigravity.door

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

    fun drain(): String = held.also { held = "" }

    fun exhausted(result: DoorAgyTurnResult.Completed): DoorAgyTurnResult.Failed? {
        if (result.incomplete) return null
        val reset = limit.reset(held) ?: return null
        return DoorAgyTurnResult.Failed(held.trim(), limited = true, quotaReset = reset)
    }
}

private const val LIMIT_BANNER = "\n⚠ RESOURCE_EXHAUSTED (code 429): Resource has been exhausted (e.g. check quota).\n"
