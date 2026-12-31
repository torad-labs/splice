package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.perf.TurnPerf
import splice.core.turn.DESKTOP_DOOR
import splice.core.util.LogSink
import splice.core.version.ClientVersionTracker
import splice.head.turn.Materialized
import splice.head.turn.Preparation
import splice.head.turn.detached.DetachedTurns
import splice.upstream.credentials.AskedModels
import java.nio.file.Path

internal class GatewayIntentAdmissionTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a nested request without its own agent ID cannot take the main capability thread`() {
        admission { parent, child, _ ->
            val main = requireNotNull(parent.ready.harness).request
            assertTrue(main.turn)
            assertEquals("draft", main.thread)
            val nested = child.ready.harness?.request
            assertFalse(nested != null && nested.turn && nested.thread == main.thread)
        }
    }

    @Test
    fun `only the parent votes for the usual model`() {
        admission { parent, child, probe ->
            for (side in listOf(probe, child)) {
                val models = AskedModels()
                models.asked("previous")
                models.asked(side.ready.built.meta.route.upstreamModel, side.ready.own)
                assertEquals("previous", models.usual(), "A side request changed the usual model")
                models.asked(parent.ready.built.meta.route.upstreamModel, parent.ready.own)
                assertEquals(parent.ready.built.meta.route.upstreamModel, models.usual())
            }
        }
    }

    @Test
    fun `a tool carrying probe and a nested request cannot cancel a detached parent`() {
        admission { parent, child, probe ->
            val drive = solDrive(NoopTerminal(), tmp.resolve("compact.jsonl"), meta = parent.ready.built.meta)
            val job = Job()
            val detached = DetachedTurns()
            drive.channel.detached.set(true)
            detached.track(job, drive)
            try {
                for (next in listOf(probe, child, parent)) {
                    val inputs = drive.inputs.copy(
                        built = next.ready.built,
                        slot = drive.inputs.slot.copy(harness = next.ready.harness),
                        perf = next.perf,
                    )
                    detached.supersede(inputs, "codex", LogSink {})
                    assertEquals(next === parent, job.isCancelled, "Wrong turn displaced the detached parent")
                }
            } finally {
                job.cancel()
                drive.slot.release()
            }
        }
    }

    private data class Admission(val ready: Preparation.Ready, val perf: TurnPerf)

    private fun admission(inspect: suspend (Admission, Admission, Admission) -> Unit) = testApplication {
        val preparation = turnPreparation(tmp, ClientVersionTracker(testedVersion = "2.1.257"))
        val results = mutableListOf<Admission>()
        application {
            routing {
                post("/v1/messages") {
                    val text = call.receiveText()
                    val request = Json.parseToJsonElement(text).jsonObject
                    val intent = GatewayIntent(call.request.headers, request)
                    val read = GatewayRead(request = request, intent = intent)
                    GatewayTurns.attach(call, GatewayTurn(text.encodeToByteArray(), DESKTOP_DOOR, null, read = read))
                    val perf = TurnPerf()
                    val result = preparation.prepareTurn(call, perf) as Materialized.Done<Preparation>
                    results.add(Admission(result.value as Preparation.Ready, perf))
                    call.respondText("ok")
                }
            }
        }
        for (kind in listOf("parent", "child", "probe")) {
            val probe = kind == "probe"
            val response = client.post("/v1/messages") {
                header(SESSION_HEADER, "draft")
                if (kind == "child") header(PARENT_AGENT_HEADER, "parent-agent")
                setBody(
                    """{"model":"claude-codex--gpt-5.6-sol","stream":${!probe},"max_tokens":${if (probe) 1 else 64},
                    "tools":[{"name":"read_draft","description":"Read","input_schema":{"type":"object"}}],
                    "messages":[{"role":"user","content":"Read $kind"}]}""",
                )
            }
            assertEquals(HttpStatusCode.OK, response.status)
        }
        inspect(results[0], results[1], results[2])
    }
}
