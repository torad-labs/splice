package splice.upstream.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures

/** Reads a runtime's reply body as a JSON object. Runtimes are told apart by what they answer, so a body that is
 *  not an object is an ordinary answer: null, recorded under [tag]. */
internal class RuntimeReplyJson(private val tag: String) {
    fun parse(text: String): JsonObject? = try {
        SpliceJson.ignoreUnknown.parseToJsonElement(text).jsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record(tag, failure)
        null
    }
}
