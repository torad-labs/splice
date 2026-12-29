// The rows and waits that the tests of this package share: a request row as it stands in a head's log, the UTC minute
// it is stamped with, and the wait until a head's rows are on disk.
package splice.head.perf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertTrue
import splice.storage.io.AsyncFileIo
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime

/** One minute in UTC, as epoch milliseconds. */
internal fun utcMinute(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
    ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()

/** The log line of one request that ended ok at [ts]. */
internal fun requestRow(ts: Long): String = """{"ts":$ts,"model":"m","outcome":"ok","in_tokens":7}"""

/** The time [line] is stamped with; a line without a numeric one fails the test. */
internal fun stampOfRow(line: String): Long =
    Json.parseToJsonElement(line).jsonObject.getValue("ts").jsonPrimitive.long

/** Returns once every row [stats] accepted for [file] has settled. */
internal fun awaitPerfWrites(file: Path, stats: PerfStats) {
    // The tracked append finishes its whole-line callback before this file's write settles.
    assertTrue(AsyncFileIo.awaitFile(file)) {
        "Perf writes did not settle: sink=${stats.sink.status()}, lane=${AsyncFileIo.workSnapshot}"
    }
}
