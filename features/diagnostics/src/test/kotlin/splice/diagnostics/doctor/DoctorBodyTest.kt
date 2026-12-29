// NEW: V4-127 — the console's doctor BODY, pinned at the seam the daemon wires.
//
// The body is DoctorCommand.reportJson, and the wiring line is a method reference to it, so this test
// is the pin for that line: it calls exactly what ControlServer's DoctorReport port will call, and it
// asserts the result is the CLI's OWN report rather than something that merely parses as JSON.
//
// WHY THE KEY SET AND NOT A VALUE: almost everything in this report is about the machine it runs on,
// so a value assertion would pin the test host. The top-level SECTION NAMES are the report's contract
// with the console — they are what the CLI's --json emits and what the console renders — and an empty
// object, a stub, or a second assembly would all fail them. That is the mutation the red proof uses.
package splice.diagnostics.doctor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

private const val OLDEST_DAYS = 9L
private const val OUTSIDE_BYTES = 5_000

class DoctorBodyTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** What the console is served: the report over what the daemon answered itself, on an install under
     *  [tmp] running [toml], whose local runtimes answer through [local]. */
    private fun consoleReport(tmp: Path, toml: String, local: LocalHttp): JsonObject {
        val shell = Files.writeString(tmp.resolve("shell"), "#!/bin/sh\nexec /bin/sh -c \"$2\"\n")
        assertTrue(shell.toFile().setExecutable(true))
        val env = DoctorInstall(tmp, toml).env(mapOf("HOME" to tmp.toString(), "SHELL" to shell.toString()))
        val answers = DaemonAnswers(
            health = """{"version":"seeded-build","heads":0,"readyHeads":0,"failedHeads":0}""",
            heads = """{"heads":[]}""",
            auth = "{}",
            trace = emptyMap(),
            unmappedTiers = emptyMap(),
        )
        val doctor = DoctorTestPorts.doctor(local = DoctorTestPorts.local(local))
        val body = UserHome.within(tmp) { doctor.reportJson(EnvReader { env[it] }, answers) }
        return json.parseToJsonElement(body).jsonObject
    }

    @Test
    fun `the console body serves the CLI own report, not a stub`(@TempDir tmp: Path) {
        val report = consoleReport(tmp, "[daemon]\n", LocalHttp { _, _, _ -> null })

        // The sections DoctorJsonReport.build always writes. A caller that got `{}`, a partial object, or
        // any second assembly would miss at least one of these by name.
        val expected = setOf("schema_version", "generated_at", "splice", "claude_code", "os", "jvm")
        assertTrue(
            report.keys.containsAll(expected),
            "the body must serve the doctor report's own sections; missing ${expected - report.keys}: ${report.keys}",
        )
        assertEquals(1, report.getValue("schema_version").jsonPrimitive.int)
        val daemon = report.getValue("checks").jsonArray.map { it.jsonObject }
            .single { it.getValue("id").jsonPrimitive.content == "daemon/daemon" }
        assertTrue("running seeded-build" in daemon.getValue("detail").jsonPrimitive.content, "$daemon")
    }

    /** V4-127 review: DoctorReportShape.stateDirUsage existed and nothing called it, so the report the
     *  console reads never carried the state dir's size or its oldest file (FEATURES.md §6: "Doctor
     *  reports the state dir size and the oldest file"). Seeded dir, exact numbers: a report that
     *  walked the wrong directory, followed a link out of it or picked the newest file fails here. */
    @Test
    fun `the report carries the state dir's size, file count and oldest file`(@TempDir tmp: Path) {
        val state = tmp.resolve("state").also { Files.createDirectories(it.resolve("logs")) }
        val now = Instant.now()
        val seeded = mapOf(
            "budgets.json" to (Duration.ofHours(1) to 10),
            "logs/daemon.log" to (Duration.ofDays(2) to 300),
            "logs/oldest.log" to (Duration.ofDays(OLDEST_DAYS) to 40),
        )
        seeded.forEach { (name, ageAndSize) ->
            val file = state.resolve(name)
            Files.write(file, ByteArray(ageAndSize.second))
            Files.setLastModifiedTime(file, FileTime.from(now.minus(ageAndSize.first)))
        }
        // A link out of the state dir is not the state dir's footprint: never followed, never counted.
        val outside = tmp.resolve("outside.bin").also { Files.write(it, ByteArray(OUTSIDE_BYTES)) }
        Files.createSymbolicLink(state.resolve("elsewhere"), outside)
        val env = EnvReader { name -> if (name == "SPLICE_STATE_DIR") state.toString() else System.getenv(name) }

        val report = json.parseToJsonElement(DoctorTestPorts.doctor().reportJson(env)).jsonObject
        val usage = report["state_dir_usage"]?.jsonObject
            ?: error("the report must carry state_dir_usage; keys: ${report.keys}")

        assertEquals(seeded.values.sumOf { it.second }.toLong(), usage.getValue("size_bytes").jsonPrimitive.long)
        assertEquals(seeded.size, usage.getValue("file_count").jsonPrimitive.int)
        assertEquals("logs/oldest.log", usage.getValue("oldest_file").jsonPrimitive.content)
        val age = usage.getValue("oldest_age_ms").jsonPrimitive.long
        assertTrue(age >= Duration.ofDays(OLDEST_DAYS).toMillis(), "the oldest file's age, not a newer one's: $age")
        assertTrue(age < Duration.ofDays(OLDEST_DAYS).plusHours(1).toMillis(), "an age, not a timestamp: $age")
        assertEquals(0, usage.getValue("unreadable_entries").jsonPrimitive.int)
    }

    @Test
    fun `an absent state dir reports an empty footprint with no oldest file`(@TempDir tmp: Path) {
        val env = EnvReader { name ->
            if (name == "SPLICE_STATE_DIR") tmp.resolve("never-created").toString() else System.getenv(name)
        }
        val usage = json.parseToJsonElement(DoctorTestPorts.doctor().reportJson(env)).jsonObject
            .getValue("state_dir_usage").jsonObject
        assertEquals(0L, usage.getValue("size_bytes").jsonPrimitive.long)
        assertEquals(0, usage.getValue("file_count").jsonPrimitive.int)
        assertEquals(JsonNull, usage.getValue("oldest_file"))
        assertEquals(JsonNull, usage.getValue("oldest_age_ms"))
    }

    @Test
    fun `the body asks for no live probes and no logs`(@TempDir tmp: Path) {
        // The console's two choices, pinned as FACTS rather than as comments: --live SENDS a request to
        // every local runtime and --with-logs puts log lines on the wire, and a console poll must never
        // do either behind the operator's back. `logs` is present only under --with-logs.
        val toml = """
            [providers.ollama]
            dialect = "openai-chat"
            base_url = "http://localhost:11434/v1"
            auth = { kind = "api-key", env = "NONE" }
            models = [{ id = "qwen3:4b", context_window = 8192 }]
        """.trimIndent()
        val asked = CopyOnWriteArrayList<String>()
        val runtime = LocalHttp { _, url, _ ->
            asked += url
            when {
                url.endsWith("/api/version") -> LocalHttpReply(200, """{"version":"0.30.5"}""")
                url.endsWith("/v1/models") -> LocalHttpReply(200, """{"data":[{"id":"qwen3:4b"}]}""")
                else -> null
            }
        }
        val report = consoleReport(tmp, toml, runtime)
        assertTrue(asked.any { it.endsWith("/v1/models") }, "the runtime was never read: $asked")
        assertTrue(asked.none { it.endsWith("/chat/completions") }, "a console poll sent a live request: $asked")
        assertTrue("logs" !in report, "a console poll must not ship log lines: ${report.keys}")
    }
}
