package splice.app.gym.supervisor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.app.gym.API
import splice.app.gym.CHAT_BODY
import splice.app.gym.GymClient
import splice.app.gym.GymDecoder
import splice.app.gym.GymServer
import splice.app.gym.PLAIN_ADMIN
import splice.app.gym.awaitBothMembers
import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.EvidenceLineVerdict
import splice.app.gym.protocol.GymEvidenceValidator
import splice.app.gym.text
import splice.app.server.ChatBoxServer
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class GymSupervisorIntegrationTest(@param:TempDir private val home: Path) {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `CLI and supervisor keep two physical attempts private and refuse to overwrite the evidence`() = serve { jvm ->
        for (entry in listOf("gym", "direct")) {
            throttle.set(true)
            val trial = GymTrial("happy-retry")
            val result = jvm.submit(trial, entry = entry)
            result.success()
            assertTrue("isolated" in result.lines)
            val path = result.output
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path.parent)))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            val rows = evidence(result, trial).getValue(trial.first)
            val starts = rows.ofKind("request")
            assertEquals(listOf("1", "2"), starts.map { it.text("attempt") })
            assertEquals(2, starts.map { it.text("request_id") }.distinct().size)
            assertEquals(2, starts.map { it.text("turn_id") }.distinct().size)
            assertEquals(listOf("429", "200"), rows.ofKind("upstream").map { it.text("status") })
            val ends = rows.ofKind("turn_complete")
            assertEquals(listOf("error", "ok"), ends.map { it.text("outcome") })
            assertEquals(JsonNull, ends.first()["usage"])
            assertEquals("8", ends.last().getValue("usage").jsonObject.text("input"))
            assertEquals("3", ends.last().getValue("usage").jsonObject.text("cacheRead"))
            val original = Files.readAllBytes(path)
            val refused = jvm.submit(trial)
            refused.refused("evidence_open_failed")
            assertFalse("started" in refused.lines)
            assertArrayEquals(original, Files.readAllBytes(path))
        }
        assertTrue(wires.none { it.contains("x-splice-gym-", true) || mgmt in it })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `preconnect failover keeps both sends on a single native request`() {
        val dead = ChatBoxServer("first")
        try {
            serve(dead.baseUrl) { jvm ->
                awaitBothMembers()
                dead.stop()
                val trial = GymTrial("happy-failover")
                val result = jvm.submit(trial)
                result.success()
                val rows = evidence(result, trial).getValue(trial.first)
                val sends = rows.ofKind("upstream")
                assertEquals(listOf("1", "2"), sends.map { it.text("upstream_attempt") })
                assertEquals(JsonNull, sends.first()["status"])
                assertEquals("200", sends.last().text("status"))
                assertEquals("ok", rows.ofKind("turn_complete").single().text("outcome"))
                val totals = listOf("request_count", "upstream_count", "turn_count")
                assertEquals(listOf("1", "2", "1"), totals.map { rows.last().text(it) })
            }
        } finally {
            dead.stop()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `admin service console and management keys cannot start the actor or open output`() = serve { jvm ->
        val forbidden = listOf(
            adminKey to "admin_key_forbidden",
            mint(PLAIN_ADMIN) to "admin_key_forbidden",
            serviceKey() to "non_ordinary_key",
            console to "privileged_key",
            mgmt to "privileged_key",
        )
        for ((secret, reason) in forbidden) {
            val result = jvm.submit(GymTrial("happy-failover"), credential = secret)
            result.refused(reason)
            assertFalse("started" in result.lines)
            assertTrue(Files.notExists(result.output))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `two overlapping grants finish in reverse while the first episode continues`() = serve { jvm ->
        val trial = GymTrial("overlapping-reversed")
        val result = jvm.submit(trial)
        result.success()
        val (a, b) = trial.ids
        val handoff = result.lines.filter { it.startsWith("grant ") || it.startsWith("finished ") }
        assertEquals(listOf("grant $a", "grant $b", "finished $b", "finished $a"), handoff)
        val rows = evidence(result, trial)
        assertEquals(setOf(a, b), rows.keys)
        assertEquals(listOf("1", "2"), rows.getValue(a).ofKind("request").map { it.text("attempt") })
        assertEquals("ok", rows.getValue(b).ofKind("turn_complete").single().text("outcome"))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `duplicate cross run and disallowed ready packets cannot expand launch scope`() = serve { jvm ->
        val manifest = GymTrial("out-of-scope-ready")
        val body = """{"run_id":"${manifest.run}","episode_ids":["${manifest.first}"]}"""
        val path = Files.writeString(home.resolve("scope.json"), body)
        val explicit = GymTrial("out-of-scope-ready")
        val cases = listOf(
            explicit to listOf("--episode-id", explicit.first),
            manifest to listOf("--manifest", path.toString()),
            GymTrial("cross-run-ready") to listOf("--max-episodes", "2"),
        )
        for ((trial, scope) in cases) {
            val result = jvm.submit(trial, scope = scope)
            result.refused("out_of_scope_ready")
            assertTrue(result.lines.any { it.startsWith("ready ") })
            assertFalse(result.lines.any { it.startsWith("grant ") })
            assertEquals("", Files.readString(result.output))
        }
        for (mode in listOf("duplicate-ready", "second-ready")) {
            val trial = GymTrial(mode)
            val limit = if (mode == "duplicate-ready") "2" else "1"
            val result = jvm.submit(trial, scope = listOf("--max-episodes", limit))
            withdrawn(trial, result, "out_of_scope_ready")
            assertTrue("cancel ${trial.first}" in result.lines)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `an unsupported receipt drains the exact terminal and withholds both credentials`() {
        val endpoint = Endpoint("unsupported")
        endpoint.run { port ->
            val trial = GymTrial("unsupported-probe", RUN_UUID, EPISODE_UUID)
            mock(port) { jvm ->
                val result = jvm.submit(trial)
                result.success()
                assertTrue("unsupported ${trial.first}" in result.lines)
                assertEquals(endpoint.line, Files.readString(result.output))
                assertEquals("unsupported", GymDecoder.read(endpoint.line).single().text("coverage"))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `conflicting enrollment cannot revoke another launch's active binding`() = serve { jvm ->
        val external = GymClient(this)
        assertEquals("true", external.enroll().text("supported"))
        external.stream().use { stream ->
            val trial = GymTrial("conflict-409", first = external.id)
            val result = jvm.submit(trial)
            result.refused("binding_unavailable")
            assertTrue("revoked: 0" in result.report)
            assertTrue("ready ${external.id}" in result.lines)
            assertEquals("", Files.readString(result.output))
            assertTrue("answer-sentinel" in send(external.native(), CHAT_BODY))
            send(request("${external.path}/close"), "")
            val rows = GymDecoder.read(stream.readText())
            assertEquals("complete", rows.last().text("coverage"))
            assertEquals("1", rows.last().text("request_count"))
            assertEquals("ok", rows.ofKind("turn_complete").single().text("outcome"))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a crash after inference revokes the grant before the launcher exits without forging a terminal`() =
        serve { jvm ->
            val trial = GymTrial("crash-mid-episode")
            val result = jvm.submit(trial, entry = "direct")
            withdrawn(trial, result, "child_closed_with_active_episodes")
            assertTrue(result.lines.any { it.startsWith("http 200 ") })
            assertTrue("Exited(code=99)" in result.report)
            assertTrue(result.lines.none { it.startsWith("finished ") })
        }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `daemon stream loss cancels a silent actor without sealing its episode`() = serve { jvm ->
        val trial = GymTrial("wait-for-cancel")
        val result = jvm.submit(trial) {
            send(request("$API/${trial.first}").DELETE())
        }
        result.refused("stream_eof_without_terminal")
        assertTrue("cancel ${trial.first}" in result.lines)
        assertEquals("", Files.readString(result.output))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a new producer epoch withholds the second grant and revokes both enrollments`() {
        val endpoint = Endpoint("epoch-change")
        endpoint.run { port ->
            mock(port) { jvm ->
                val trial = GymTrial("second-ready", RUN_UUID, EPISODE_UUID)
                val result = jvm.submit(trial)
                result.refused("producer_epoch_changed")
                assertTrue("cancel ${trial.first}" in result.lines)
                assertEquals(listOf("grant ${trial.first}"), result.lines.filter { it.startsWith("grant ") })
                assertEquals(trial.ids.toSet(), endpoint.deleted)
                assertTrue("revoked: 2" in result.report)
                assertEquals("", Files.readString(result.output))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `malformed oversized and rights carrying packets abort without leaking launcher descriptors`() = serve { jvm ->
        // Warm the isolated JVM's classpath, HTTP client and native library before comparing /proc/self/fd.
        val warm = GymTrial("happy-failover")
        val baseline = jvm.submit(warm)
        baseline.success()
        val cases = listOf(
            "send-broken-after-grant" to "invalid_json",
            "send-trunc-after-grant" to "truncated_packet",
            "send-scm-rights-after-grant" to "unexpected_ancillary",
        )
        for ((mode, reason) in cases) {
            val trial = GymTrial(mode)
            val result = jvm.submit(trial)
            withdrawn(trial, result, reason)
            assertEquals(baseline.descriptors, result.descriptors, mode)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `overlapping sessions pin independent manifest policies in their evidence`() = serve { jvm ->
        val trial = GymTrial("overlapping-reversed")
        val body = """{"run_id":"${trial.run}","tool_policy":{"deny_tools":["private-name"]},"episodes":[
            {"episode_id":"${trial.first}"},{"episode_id":"${trial.second}","tool_policy":{"allow_tools":[]}}]}"""
        val path = Files.writeString(home.resolve("policies.json"), body)
        val result = jvm.submit(trial, scope = listOf("--manifest", path.toString()))
        result.success()
        val lines = Files.readAllLines(result.output)
        assertTrue(lines.none { "private-name" in it })
        val rows = lines.map { Json.parseToJsonElement(it).jsonObject }
        val policies = mapOf(
            trial.first to ToolSurfacePolicy(denyTools = listOf("private-name")),
            trial.second to ToolSurfacePolicy(emptyList()),
        )
        for ((id, policy) in policies) {
            val group = rows.filter { it.text("episode_id") == id }
            val digest = ToolSurfacePolicyCodec.digest(policy)
            assertEquals("complete", group.last().text("coverage"))
            assertEquals("0", group.last().text("disallowed_calls_count"))
            for (row in group.filterNot { it.text("kind") == "upstream" }) {
                assertEquals(digest, row.text("tool_policy_digest"))
            }
        }
    }

    private fun serve(firstMember: String? = null, test: GymServer.(GymSupervisorJvm) -> Unit) {
        GymServer(home, firstMember).run {
            GymSupervisorJvm(home, control, listen, key, mgmt).use { test(it) }
        }
    }

    private fun mock(port: Int, test: (GymSupervisorJvm) -> Unit) {
        val paths = splice.core.config.StatePaths(baseOverride = home.resolve("state"))
        val management = splice.core.config.MgmtKey(paths).get()
        Files.writeString(home.resolve("splice.toml"), "[daemon]\ncontrol_port = $port\n")
        GymSupervisorJvm(home, port, port, "fixture-inference", management, "chat").use(test)
    }

    private fun GymServer.withdrawn(trial: GymTrial, result: GymReport, reason: String) {
        result.refused(reason)
        assertTrue("grant ${trial.first}" in result.lines)
        assertTrue("revoked: 1" in result.report)
        send(request("$API/${trial.first}/stream"), status = 404)
        val prefix = Files.readString(result.output)
        assertFalse("terminal" in prefix || "revoked" in prefix)
    }

    private fun evidence(result: GymReport, trial: GymTrial): Map<String, List<JsonObject>> {
        val text = Files.readString(result.output)
        assertTrue(text.endsWith('\n') && '\r' !in text)
        val lines = text.dropLast(1).split('\n')
        val records = lines.groupBy { Json.parseToJsonElement(it).jsonObject.text("episode_id") }
        val epoch = Json.parseToJsonElement(lines.first()).jsonObject.text("producer_epoch")
        val rows = records.mapValues { (id, group) ->
            val validator = GymEvidenceValidator(trial.run, id, epoch)
            for (line in group) assertFalse(validator.accept(line) is EvidenceLineVerdict.Invalid)
            assertEquals(EvidenceEofVerdict.Complete, validator.finishAtEof())
            GymDecoder.read(group.joinToString("\n", postfix = "\n"))
        }
        val sent = result.lines.filter { it.startsWith("http ") }.map { it.substringAfterLast(' ') }
        val seen = rows.values.flatten().ofKind("request").map { it.text("request_id") }
        assertEquals(sent.sorted(), seen.sorted())
        return rows
    }

    private fun List<JsonObject>.ofKind(kind: String): List<JsonObject> = filter { it.text("kind") == kind }
}
