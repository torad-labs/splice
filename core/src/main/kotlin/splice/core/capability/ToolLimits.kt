// NEW: the limits on a tool splice answers inside a turn (docs/specs/harness.md, decision 14): how long one call may
// take, how large its result may be, and how many rounds of one request splice answers. A capability's table and a
// mode's table in splice.toml each set them for their own tools; a tool whose source sets none has the defaults.
package splice.core.capability

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** One tool's limits. [maxRounds] null is no cap: a request's rounds end as a harness's tool loop ends. */
public data class ToolLimits(
    val timeoutS: Int = DEFAULT_TOOL_TIMEOUT_S,
    val maxResultBytes: Int = DEFAULT_MAX_RESULT_BYTES,
    val maxRounds: Int? = null,
)

/** The values each limit takes, and how a table's value is read as one. */
public class ToolLimitRanges {
    public val timeouts: LongRange = 1L..MAX_TIMEOUT_S
    public val resultBytes: LongRange = RESULT_BYTES_FLOOR..RESULT_BYTES_CEILING
    public val rounds: LongRange = 1L..MAX_ROUNDS_LIMIT

    /** [value] as a whole number within [range]; null when it is anything else, a number written as a string too. */
    public fun whole(value: JsonElement, range: LongRange): Int? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in range }?.toInt()

    /** What a finding says a key outside [range] must be, counted in [unit]. */
    public fun mustBe(unit: String, range: LongRange): String =
        "must be a whole number of $unit from ${range.first} to ${range.last}"
}

/** The keys the limits are written under, in a capability's table and in a mode's. */
public const val TIMEOUT_S_KEY: String = "timeout_s"
public const val MAX_RESULT_BYTES_KEY: String = "max_result_bytes"
public const val MAX_ROUNDS_KEY: String = "max_rounds"

// why: the minute decision 1 of docs/specs/harness.md declares in its example, and the founder's ruling for every
// tool splice answers (2027-01-01). A tool whose work needs longer names its own `timeout_s`.
public const val DEFAULT_TOOL_TIMEOUT_S: Int = 60

// why: 256 KiB, the founder's ruling for a tool's result (2027-01-01): about 64,000 tokens of text, more than a model
// reads usefully in one result and far under a request body's own limits.
public const val DEFAULT_MAX_RESULT_BYTES: Int = 262_144

// why: an hour, the longest hold seen to draw no retry and no second request from Claude Code (2.1.326, a worker
// that answered after 59 min 50 s; docs/specs/harness.md, Seen with Claude Code).
private const val MAX_TIMEOUT_S = 3600L

// why: room for the line that says a result was cut, whatever the tool is called.
private const val RESULT_BYTES_FLOOR = 1024L

// why: 16 MiB, under the 32 MiB a Messages request may be, so one result never makes a request the provider refuses
// for its size alone.
private const val RESULT_BYTES_CEILING = 16_777_216L

// why: a cap is a bound somebody chose; past ten thousand rounds it bounds nothing a person would wait for.
private const val MAX_ROUNDS_LIMIT = 10_000L
