package splice.usage.quota

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import splice.core.usage.EPOCH_MILLIS_FLOOR
import splice.core.util.HandledFailures
import java.time.DateTimeException
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

/** How the usage bodies write one value. A vendor may quote a number, so a quoted number is read as one; a text is
 *  only ever a quoted value. */
internal class QuotaScalars {
    fun num(el: JsonElement?): Double? = (el as? JsonPrimitive)?.let { p ->
        p.doubleOrNull ?: p.content.toDoubleOrNull()
    }

    fun int(el: JsonElement?): Long? = (el as? JsonPrimitive)?.let { p ->
        p.longOrNull ?: p.content.toLongOrNull()
    }

    fun str(el: JsonElement?): String? = (el as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** An ISO date and time in epoch seconds; one that does not parse is no reset, recorded as [operation]. */
    fun iso(el: JsonElement?, operation: String): Long? {
        val text = str(el) ?: return null
        return try {
            OffsetDateTime.parse(text).toEpochSecond()
        } catch (failure: DateTimeException) {
            HandledFailures.record(operation, failure)
            null
        }
    }

    /** A reset instant in epoch seconds, from seconds or from milliseconds. */
    fun epochSeconds(value: Long): Long =
        if (value < EPOCH_MILLIS_FLOOR) value else TimeUnit.MILLISECONDS.toSeconds(value)
}
