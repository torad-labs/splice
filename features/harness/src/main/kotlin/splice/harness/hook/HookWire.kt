// NEW: the JSON an out-of-process hook answers in (modes/README.md, "Hooks"): `{"answer": "pass"}`, `context`, `model`,
// `refuse`, `rewrite` (with `body`), `replace` or `continue` (with `text`). A hook may answer only for its own moment.
package splice.harness.hook

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.parse.lenientJson
import splice.core.util.JsonScalars

/** Result of parsing an out-of-process hook worker's wire reply. */
internal sealed class HookWireAnswer {
    data class Parsed(val answer: HookAnswer) : HookWireAnswer()

    data class Invalid(val why: String) : HookWireAnswer()
}

internal class HookWire {
    /** The answer [text] holds, or [HookWireAnswer.Invalid] when malformed, unknown, or missing required fields. */
    fun answer(text: String, mode: String): HookWireAnswer {
        val obj = JsonScalars.strictObjectOrNull(lenientJson, text.trim())
            ?: return HookWireAnswer.Invalid("returned malformed JSON")
        val name = JsonScalars.strIfString(obj[HOOK_ANSWER_KEY]).takeIf(String::isNotEmpty)
            ?: return HookWireAnswer.Invalid("returned no answer")
        return read(name, obj, mode)
    }

    /** [answer] when its moment takes it, else null. */
    fun valid(answer: HookAnswer, moment: HookMoment): HookAnswer? = answer.takeIf { moment in moments(it) }

    private fun read(name: String, obj: JsonObject, mode: String): HookWireAnswer = when (name) {
        "pass" -> HookWireAnswer.Parsed(HookAnswer.Pass)
        "context" -> holding(name, text(obj)?.let(HookAnswer::AddContext))
        "model" -> holding(name, chosenModel(obj))
        "refuse" -> HookWireAnswer.Parsed(reason(obj, mode))
        "rewrite" -> rewritten(obj)
        "replace" -> holding(name, text(obj)?.let(HookAnswer::Replace))
        "continue" -> holding(name, text(obj)?.let(HookAnswer::Continue))
        else -> HookWireAnswer.Invalid("returned an unknown answer")
    }

    /** [answer], or null where a [name] answer came without the field it is made of. */
    private fun holding(name: String, answer: HookAnswer?): HookWireAnswer =
        answer?.let(HookWireAnswer::Parsed) ?: HookWireAnswer.Invalid("returned $name without its value")

    /** The text [obj] holds, which may be empty but not missing. */
    private fun text(obj: JsonObject): String? =
        (obj[HOOK_TEXT_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun chosenModel(obj: JsonObject): HookAnswer? =
        (JsonScalars.str(obj, HOOK_MODEL_KEY) ?: JsonScalars.str(obj, HOOK_TEXT_KEY))
            ?.takeIf(String::isNotBlank)?.let(HookAnswer::ChooseModel)

    private fun reason(obj: JsonObject, mode: String): HookAnswer {
        val reason = JsonScalars.str(obj, HOOK_REASON_KEY) ?: JsonScalars.str(obj, HOOK_TEXT_KEY)
        return HookAnswer.Refuse(reason ?: "mode $mode refused the turn")
    }

    private fun rewritten(obj: JsonObject): HookWireAnswer =
        (obj[HOOK_BODY_KEY] as? JsonObject)?.let { HookWireAnswer.Parsed(HookAnswer.Rewrite(it)) }
            ?: HookWireAnswer.Invalid("returned rewrite without a JSON object body")

    /** The moments each answer is taken at (modes/README.md, "Hooks"): a hook may answer for its own moment only. */
    private fun moments(answer: HookAnswer): Set<HookMoment> = when (answer) {
        HookAnswer.Pass, is HookAnswer.Refuse, is HookAnswer.Failed -> HookMoment.entries.toSet()
        is HookAnswer.AddContext, is HookAnswer.ChooseModel -> setOf(HookMoment.SESSION_START)
        is HookAnswer.Rewrite -> setOf(HookMoment.BEFORE_TOOL_CALL, HookMoment.REQUEST, HookMoment.RESPONSE)
        is HookAnswer.Replace -> setOf(HookMoment.AFTER_TOOL_CALL, HookMoment.ON_STOP)
        is HookAnswer.Continue -> setOf(HookMoment.ON_STOP)
    }
}

private const val HOOK_ANSWER_KEY = "answer"
private const val HOOK_TEXT_KEY = "text"
internal const val HOOK_MODEL_KEY = "model"
private const val HOOK_REASON_KEY = "reason"
private const val HOOK_BODY_KEY = "body"
