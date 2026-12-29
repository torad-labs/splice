// The hourly totals keep what they worked out about an hour across restarts. A kept answer is shown only while the
// hour, and the files it was worked out from, are still the ones it answered.
package splice.usage.sources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.perf.PerfArchiveName
import splice.core.util.WallClock
import splice.head.usage.EconomicsStore
import splice.head.usage.TurnEconomics
import java.nio.file.Files
import java.nio.file.Path

private const val EARLY = 20 * PROBE_HOUR
private const val LATE = 23 * PROBE_HOUR

// Fresh input 2 at $3, cached 2 at $0.30, written 1 at $6 and output 10 at $15, each per million tokens.
private const val WORK_USD = 1.626e-4

class EconomicsKeptAnswersTest {
    @TempDir
    lateinit var dir: Path

    private val log get() = dir.resolve("head-perf.jsonl")
    private val rollup get() = dir.resolve("economics.json")
    private val judgments get() = dir.resolve("head-perf-probe-judgments.json")

    private var now = EARLY + 123

    @BeforeEach
    fun logOneRequestInEachHour() {
        Files.writeString(log, atHour(EARLY + 123, MODELED_WORK_ROW) + atHour(LATE + 123, MODELED_WORK_ROW))
    }

    @Test
    fun `an hour whose cache writes were restored is priced from its rows`() {
        val store = EconomicsStore(rollup, TurnPrice(null), WallClock { now }, log = { })
        store.record(work())
        store.flushNow()
        val whole = Files.readString(rollup)

        Files.writeString(rollup, whole.replace("\"cache_write_tokens\":1", "\"cache_write_tokens\":0"))
        assertEquals(1L, count(started().read(), "unpriced_turns"), "its rows are not the turns it counted")

        Files.writeString(rollup, whole)
        val restored = started().read()
        assertEquals(0L, count(restored, "unpriced_turns"), "its rows are the turns it counts now")
        assertEquals(WORK_USD, usd(restored), 1e-12)
    }

    @Test
    fun `an hour restored with its own plan split keeps the cost it recorded`() {
        val store = store(dir, WallClock { now })
        store.record(work())
        store.flushNow()
        val split = Files.readString(rollup).replace(Regex(""""cost_usd":[^,]+"""), "\"cost_usd\":0.25")

        Files.writeString(rollup, split.replace(Regex(""","plan_[a-z_]+":[0-9.]+"""), ""))
        assertEquals(WORK_USD, usd(started().read()), 1e-12, "an hour never split is priced from its rows")

        Files.writeString(rollup, split)
        assertEquals(0.25, usd(started().read()), 1e-12, "an hour with a split has nothing to work out")
    }

    @Test
    fun `an archive restored beside an empty live log brings its hour back`() {
        val archives = Files.createDirectory(dir.resolve("archive"))
        Files.writeString(log.resolveSibling("${log.fileName}.1"), atHour(LATE + 123, MODELED_WORK_ROW))
        Files.writeString(log, "")
        val store = store(dir, WallClock { now })
        store.record(work())
        now = LATE + 123
        store.record(work())
        val route = EconomicsRoute(EconomicsStoreSource(store, PerfRowsFileSource(log, archives)))
        assertEquals(listOf(EARLY), route.read().notRead, "no file holds the hour's request")

        val archive = archives.resolve(PerfArchiveName(log.fileName.toString()).of(EARLY + PROBE_HOUR))
        Files.writeString(archive, atHour(EARLY + 123, MODELED_WORK_ROW))

        val restored = route.read()
        assertEquals(emptyList<Long>(), restored.notRead)
        assertEquals(setOf(EARLY, LATE), restored.hours.keys)
    }

    @Test
    fun `an hour whose failed count no longer covers its probe is not shown below zero`() {
        recordProbeAndWork()
        assertEquals(0L, count(started().read(), "failed_turns"), "the probe is taken off the one failed request")

        Files.writeString(rollup, Files.readString(rollup).replace("\"failed_turns\":1", "\"failed_turns\":0"))

        val corrected = started().read()
        assertEquals(listOf(EARLY), corrected.notRead, "the log holds more probes than the hour counted")
        assertEquals(setOf(LATE), corrected.hours.keys)
    }

    @Test
    fun `an hour an earlier build judged stays shown though its log is gone`() {
        recordProbeAndWork()
        assertEquals(1L, count(started().read(), "turns"))
        val saved = Json.parseToJsonElement(Files.readString(judgments)).jsonObject
        val hours = saved.getValue("hours").jsonArray.map { JsonObject(it.jsonObject - "costs") }
        Files.writeString(judgments, JsonObject(saved + ("hours" to JsonArray(hours))).toString())
        Files.writeString(log, atHour(LATE + 123, MODELED_WORK_ROW))

        val upgraded = started().read()

        assertEquals(1L, count(upgraded, "turns"), "the probe stays taken off")
        assertEquals(emptyList<Long>(), upgraded.notRead)
    }

    @Test
    fun `a kept file that names no usable path is set aside and the hours are judged again`() {
        recordProbeAndWork()
        val first = started().read()
        val saved = Json.parseToJsonElement(Files.readString(judgments)).jsonObject
        val marks = saved.getValue("marks").jsonArray
            .map { JsonObject(it.jsonObject + ("path" to JsonPrimitive("head\u0000perf.jsonl"))) }
        Files.writeString(judgments, JsonObject(saved + ("marks" to JsonArray(marks))).toString())

        assertEquals(first, started().read())
    }

    private fun work(): TurnEconomics = turn("synthetic", 5, 100, 50, 3L to 2L)

    /** What a daemon started now answers: every file is read again, the kept answers among them. */
    private fun started(): EconomicsRoute =
        EconomicsRoute(EconomicsStoreSource(store(dir, WallClock { now }), PerfRowsFileSource(log), probePrice))

    /** The early hour counted a failed probe beside its request; the late one counted its request alone. */
    private fun recordProbeAndWork() {
        Files.writeString(
            log,
            atHour(EARLY + 123, SYNTHETIC_PROBE_ROW, MODELED_WORK_ROW) + atHour(LATE + 123, MODELED_WORK_ROW),
        )
        val store = store(dir, WallClock { now })
        store.record(turn("", 0, 30, 15, 2L to 1L), outcome = "error:upstream-failed")
        store.record(work())
        now = LATE + 123
        store.record(work())
        store.flushNow()
    }

    private fun early(answer: EconomicsAnswer): JsonObject = answer.hours.getValue(EARLY)

    private fun count(answer: EconomicsAnswer, field: String): Long = early(answer).getValue(field).jsonPrimitive.long

    private fun usd(answer: EconomicsAnswer): Double = early(answer).getValue("cost_usd").jsonPrimitive.double
}
