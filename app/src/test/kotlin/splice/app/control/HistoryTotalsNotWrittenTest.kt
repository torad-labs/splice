// NEW: Dec 29, 2026 — a history save that could not write the session totals says so. The save dropped the old
// sessions in memory, the write to their file failed, and the answer was still a clean `{}`: the next start read the
// file and every total the person had just deleted was back.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.ReadOnlyFolder
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.perf.PerfStats
import splice.head.perf.SessionTotals
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.PerfStatsSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration.Companion.days

private const val SERVED = "codex"
private const val LAST_WEEK = "c3c3c3c3"
private const val TODAY = "d4d4d4d4"

class HistoryTotalsNotWrittenTest {
    @TempDir
    lateinit var tmp: Path

    private val paths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }

    /** In a folder of its own, so the disk can refuse this file's writes and no other the save makes. */
    private val file by lazy { Files.createDirectory(tmp.resolve("totals")).resolve("session-totals.json") }

    /** The provider's live totals: one session last active ten days ago and one now, already on disk. */
    private val totals by lazy {
        val now = System.currentTimeMillis()
        val spent = mapOf(PerfKeys.IN_TOKENS to 100L, PerfKeys.OUT_TOKENS to 10L)
        SessionTotals(file, TurnPrice(null), log = { }).also {
            it.add(LAST_WEEK, "gpt-5.6-sol", spent, now - 10.days.inWholeMilliseconds)
            it.add(TODAY, "gpt-5.6-sol", spent, now)
            it.flushNow()
        }
    }

    private fun books() = GatewayBooks(
        provider = SERVED,
        key = SERVED,
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, null) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = ""
            },
            perf = PerfStatsSource(PerfStats(paths.perfStatsFile(SERVED), totals = totals)),
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        billing = GatewayBilling("api-key", family = null),
    )

    /** A daemon whose gateway serves the one provider; [act] calls its routes with the console's key. */
    private fun serving(act: suspend (HttpClient, base: String, key: String) -> Unit) {
        val mgmt = MgmtKey(paths)
        val served = listOf(books())
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        control.fixture.gatewayBooks = GatewayBooksSource { served }
        control.fixture.turnStatistics = paths
        val client = HttpClient(CIO)
        try {
            runBlocking {
                control.start()
                act(client, "http://127.0.0.1:${control.listeningPort}", mgmt.get())
            }
        } finally {
            client.close()
            control.stop()
            totals.flushNow()
        }
    }

    @Test
    fun `a save that could not write the session totals names them, and the next save finishes the cut`() =
        serving { client, base, key ->
            val read = client.get("$base/api/history?days=1") { header("Authorization", "Bearer $key") }.bodyAsText()
            val cut = Json.parseToJsonElement(read).jsonObject.getValue("cut").jsonObject
                .getValue("cutoff_epoch_ms").jsonPrimitive.content
            val save: suspend () -> String = {
                client.put("$base/api/history") {
                    header("Authorization", "Bearer $key")
                    setBody("""{"days":"1","delete_before_epoch_ms":$cut}""")
                }.bodyAsText()
            }

            Files.setPosixFilePermissions(file.parent, PosixFilePermissions.fromString("r-x------"))
            val refused = try {
                ReadOnlyFolder.assumeRefuses(file.parent)
                save().also {
                    assertTrue(LAST_WEEK in Files.readString(file), "the file a restart reads still holds the session")
                }
            } finally {
                Files.setPosixFilePermissions(file.parent, PosixFilePermissions.fromString("rwx------"))
            }
            val notDeleted = Json.parseToJsonElement(refused).jsonObject["not_deleted"]?.jsonPrimitive?.content
            assertTrue("what each session cost" in notDeleted.orEmpty(), "the save names what it did not cut: $refused")

            assertEquals("{}", save(), "the same save, once the disk takes the write, has nothing left to report")
            val written = Files.readString(file)
            assertFalse(LAST_WEEK in written, "the session from before the cut is gone from the file: $written")
            assertTrue(TODAY in written, "the session inside the window is kept: $written")
        }
}
