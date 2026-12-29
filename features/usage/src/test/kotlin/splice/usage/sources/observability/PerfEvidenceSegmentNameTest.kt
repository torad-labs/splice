// The receipt for the request evidence names each file it vouches for, and a file's name holds the time it was started.
// A receipt that names one with a time no clock can show is damaged, and the performance query says so. It failed as a
// whole instead: the name was taken for a good one, and working out its time threw.
package splice.usage.sources.observability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.util.toMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceInterval
import splice.head.perf.RequestEvidencePrefix
import splice.head.perf.RequestEvidenceProof
import splice.head.perf.RequestEvidenceProofFormat
import splice.head.perf.RequestEvidenceRetention
import splice.storage.config.StatePaths
import splice.usage.observability.PerfOfflineSources
import splice.usage.perf.query.PerfQueryHttp
import splice.usage.perf.query.PerfQueryService
import java.nio.file.Files
import java.nio.file.Path

private const val PAST_ANY_CLOCK = "evidence-test-9223372036854775808-00000000-0000-0000-0000-000000000000.jsonl"
private const val TWO_HOURS_MS = 7_200_000L

class PerfEvidenceSegmentNameTest {
    @Test
    fun `a receipt that names a file with an impossible time is reported as damaged`(@TempDir root: Path) {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val now = System.currentTimeMillis()
        val folder = Files.createDirectories(paths.perfEvidenceDir)
        Files.writeString(
            folder.resolve(RequestEvidenceProofFormat.COVERAGE_FILE),
            Json.encodeToString(
                RequestEvidenceProof(
                    asOfMs = now,
                    heads = listOf("test"),
                    intervals = listOf(RequestEvidenceInterval("test", "boot", now - TWO_HOURS_MS, now)),
                    prefixes = listOf(RequestEvidencePrefix(PAST_ANY_CLOCK, 10L, "0".repeat(64))),
                ),
            ),
        )
        Files.writeString(
            folder.resolve(RequestEvidenceFormat.RETENTION_FILE),
            Json.encodeToString(RequestEvidenceRetention(expiredSegments = 1L, expiredBeforeWriteMs = now)),
        )

        PerfOfflineSources(paths, setOf("test")).use { sources ->
            testApplication {
                application {
                    routing {
                        get("/api/perf/summary") {
                            val asked = call.request.queryParameters.toMap().mapValues { (_, values) -> values.first() }
                            val service = PerfQueryService(sources)
                            val answer = PerfQueryHttp.evaluate(asked, service, "summary", System.currentTimeMillis())
                            call.respondText(answer.toString(), ContentType.Application.Json)
                        }
                    }
                }

                val answer = client.get("/api/perf/summary?contract=1&source=evidence&window=1h&head=test")

                val body = answer.bodyAsText()
                assertEquals(HttpStatusCode.OK, answer.status, body)
                assertTrue("evidence_proof_malformed" in body, body)
            }
        }
    }
}
