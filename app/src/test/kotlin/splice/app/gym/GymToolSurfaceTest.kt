package splice.app.gym

import io.ktor.http.Headers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ConsolePorts
import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.EvidenceLineVerdict
import splice.app.gym.protocol.GymEvidenceValidator
import splice.app.mods.sessions.InstalledModNames
import splice.app.mods.sessions.ModLaunches
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.turn.GymHeaders
import splice.core.turn.GymOutcome
import splice.core.turn.GymTransport
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.util.JsonScalars
import java.nio.file.Path
import java.util.UUID

private const val POLICY_JSON = """{"allow_tools":["Read"],"deny_tools":["private-name"]}"""

class GymToolSurfaceTest {
    private val policy = ToolSurfacePolicy(listOf("Read"), listOf("private-name"))
    private val digest = ToolSurfacePolicyCodec.digest(policy)

    @Test
    fun `management accepts only strict policies and preserves legacy receipts`(@TempDir home: Path) =
        GymServer(home).run {
            val plain = GymClient(this)
            val legacy = plain.enroll()
            assertEquals(8, legacy.size)
            plain.close()
            val episode = GymClient(this)
            val prefix = episode.form.dropLast(1) + ""","tool_policy":"""
            for (invalid in listOf(
                "null",
                "[]",
                """{"deny_tools":false}""",
                """{"unknown":true}""",
                """{"allow_tools":[],"allow_tools":null}""",
                """{},"unknown":true""",
                """{},"tool_policy":{}""",
            )) send(request(API), "$prefix$invalid}", 400)
            val receipt = enroll("$prefix$POLICY_JSON}")
            assertEquals(legacy.keys + GYM_TOOL_POLICY_DIGEST, receipt.keys)
            assertEquals(digest, receipt.text(GYM_TOOL_POLICY_DIGEST))
            assertEquals("true", receipt.text("supported"))
            send(request("${episode.path}/close"), "")
            val row = obj(send(request("${episode.path}/stream")))
            assertEquals(digest, row.text(GYM_TOOL_POLICY_DIGEST))
            assertEquals("0", row.text(DISALLOWED_CALLS))
        }

    @Test
    fun `unsupported enrollment has no active policy digest on the receipt or evidence`(@TempDir home: Path) =
        GymServer(home).run {
            val probe = GymClient(this)
            val form = probe.form.replace(""""command":"box"""", """"command":"missing"""")
            val receipt = enroll(form.dropLast(1) + ""","tool_policy":$POLICY_JSON}""")
            assertEquals("false", receipt.text("supported"))
            assertEquals("principal_or_command_unavailable", receipt.text("reason"))
            assertFalse(GYM_TOOL_POLICY_DIGEST in receipt)
            val terminal = probe.close().single()
            assertEquals("unsupported", terminal.text("coverage"))
            assertFalse(GYM_TOOL_POLICY_DIGEST in terminal)
        }

    @Test
    fun `the messages binding survives close and revocation without any correlation`(@TempDir dir: Path) = runTest {
        val installed = object : InstalledModNames {
            override fun names(): Set<String> = emptySet()
        }
        val grants = ConsolePorts().apply { modLaunches = ModLaunches(dir, {}, installed) }.gym
        val process = ProcessBuilder("sleep", "60").start()
        try {
            val launcher = checkNotNull(GymLauncher.Capture.of(process.pid()))
            val session = uuid()
            val body = """{"run_id":"${uuid()}","episode_id":"${uuid()}","ingress":"messages",
                "session_id":"$session","launcher_pid":${process.pid()},"tool_policy":$POLICY_JSON}"""
            val binding = checkNotNull(GymEnrollment.Reader.parse(body))
            val grant = checkNotNull(grants.enroll(binding, launcher))
            assertNull(grants.resolve(uuid()))
            assertEquals(policy, grants.resolve(session)?.policy)
            assertTrue(grant.episode.close())
            assertNull(grant.episode.begin(GymRequest(uuid(), 1, 1)))
            assertEquals(digest, grants.resolve(session)?.policyDigest)
            assertTrue(grants.revoke(binding.episode))
            assertNull(grants.find(binding.episode))
            assertEquals(policy, grants.resolve(session)?.policy)
            assertNull(grants.enroll(binding, launcher))
            assertNull(ConsolePorts().gym.resolve(session))
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `native policies require the authenticated binding not optional Gym headers`(@TempDir home: Path) =
        GymServer(home).run {
            val client = GymClient(this)
            val body = client.form.dropLast(1) + ""","tool_policy":$POLICY_JSON}"""
            val binding = checkNotNull(GymEnrollment.Reader.parse(body))
            val caller = checkNotNull(binding.principal)
            val process = checkNotNull(GymLauncher.Capture.of(binding.pid))
            val stream = GymStream(binding.run, binding.episode, uuid(), digest)
            val grant = GymGrant(binding, GymEpisode(stream, process, 2, null))
            val policies = GymSessionPolicies().apply { install(grant) }
            val id = binding.session
            val owner = binding.owner
            val keyId = caller.keyId
            val invalid = Headers.build {
                append(LocalLaunchHeaders.GYM_SESSION, id)
                append(LAUNCH_OWNER_HEADER, owner)
                append(GymHeaders.PROOF, "invalid")
                append(GymHeaders.DECISION, "invalid")
                append(GymHeaders.GYM_REQUEST_ID, "invalid")
            }
            for (headers in listOf(Headers.Empty, invalid)) {
                assertNull(grant.native(headers, caller))
                assertEquals(policy, policies.resolveNative(id, owner, keyId, PERSON, "box")?.policy)
            }
            assertNull(policies.resolve(id))
            assertNull(policies.resolveNative(id, "other", keyId, PERSON, "box"))
            assertNull(policies.resolveNative(id, owner, "other", PERSON, "box"))
            assertNull(policies.resolveNative(id, owner, keyId, "other", "box"))
            assertNull(policies.resolveNative(id, owner, keyId, PERSON, "other"))
            grant.episode.revoke()
            assertEquals(digest, policies.resolveNative(id, owner, keyId, PERSON, "box")?.policyDigest)
        }

    @Test
    fun `shaping and denied calls join to each turn with no payload and exact sealed totals`() = runTest {
        val process = ProcessBuilder("sleep", "60").start()
        try {
            val stream = GymStream(uuid(), uuid(), uuid(), digest)
            val launcher = checkNotNull(GymLauncher.Capture.of(process.pid()))
            val episode = GymEpisode(stream, launcher, 20, null)
            checkNotNull(episode.subscribe())
            for (attempt in 1..2) {
                val turn = checkNotNull(episode.begin(GymRequest(uuid(), 1, attempt)))
                val surface = splice.core.turn.ActiveToolSurface(policy, digest, turn)
                surface.shapeOpenAiChatRequest(obj("""{"tools":[{"name":"Read"},{"name":"private-name"}]}"""))
                turn.upstream(GymTransport.HTTP, 200, 1)
                repeat(attempt) { turn.onDisallowedToolCall(DisallowedToolCallMode.REFUSE) }
                turn.completed(GymOutcome.ERROR, null)
                turn.onDisallowedToolCall(DisallowedToolCallMode.RETURN_TOOL_ERROR)
            }
            assertTrue(episode.close())
            val lines = mutableListOf<String>()
            episode.pump { lines.add(it.decodeToString().removeSuffix("\n")) }
            checkEvidence(stream, lines)
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    private fun checkEvidence(stream: GymStream, lines: List<String>) {
        val rows = lines.map(::obj)
        assertFalse(lines.any { "private-name" in it || "Read" in it })
        assertEquals((1..lines.size).toList(), rows.map { it.text("seq").toInt() })
        val events = rows.filter { it.text("kind") == DISALLOWED_EVENT }
        assertEquals(listOf("1", "1", "2"), events.map { it.text(DISALLOWED_CALLS) })
        assertTrue(events.all { it.text(ENFORCEMENT_MODE) == "refuse" })
        val counts = rows.filter { it.text("kind") in setOf("request", "turn_complete") }
        assertTrue(counts.all { it.text(DECLARED_TOOLS) == "2" && it.text(FILTERED_TOOLS) == "1" })
        assertEquals("3", rows.last().text(DISALLOWED_CALLS))
        val validator = validator(stream)
        lines.forEach { validator.accept(it) }
        assertEquals(EvidenceEofVerdict.Complete, validator.finishAtEof())
        for (bad in listOf(
            lines[2].replace(digest, "0".repeat(64)),
            lines[2].replace("refuse", "invalid"),
            lines[2].dropLast(1) + ""","name":"forbidden"}""",
            lines[2].replace("\"disallowed_calls_count\":1", "\"disallowed_calls_count\":2"),
            lines.first().replace("\"filtered_tools_count\":1", "\"filtered_tools_count\":-1"),
            lines[3].replace("\"declared_tools_count\":2", "\"declared_tools_count\":3"),
            lines.last().replace("\"disallowed_calls_count\":3", "\"disallowed_calls_count\":2"),
        )) {
            val index = obj(bad).text("seq").toInt() - 1
            val check = validator(stream)
            lines.take(index).forEach { check.accept(it) }
            assertTrue(check.accept(bad) is EvidenceLineVerdict.Invalid)
        }
    }

    private fun validator(stream: GymStream) =
        GymEvidenceValidator(stream.run, stream.episode, stream.epoch, toolPolicyDigest = stream.toolPolicyDigest)

    private fun obj(text: String): JsonObject = checkNotNull(JsonScalars.strictObjectOrNull(Json, text))

    private fun uuid(): String = UUID.randomUUID().toString()
}
