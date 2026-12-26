package splice.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.capability.Capability
import splice.core.capability.CapabilityCaller
import splice.core.capability.CapabilityCalling
import splice.core.capability.CapabilityTool
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.harness.hook.HookAnswer
import splice.harness.hook.HookCall
import splice.harness.hook.HookMoment
import splice.harness.hook.HookRun
import splice.harness.hook.HookSpec
import splice.harness.hook.HookWorker
import splice.harness.hook.ModeHookPort
import java.nio.file.Path

class ModeHookModelPreservationTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)

    @AfterEach
    fun close() = rig.close()

    @Test
    fun `a session-start model hook preserves agent-added tools, prompts, and chained request rewrites`() =
        runBlocking {
            val hooks = ModeHookPort { _ ->
                listOf(
                    spec("model-picker", HookMoment.SESSION_START, 0) { HookAnswer.ChooseModel("astra-small") },
                    spec("first-req", HookMoment.REQUEST, 0) { call ->
                        HookAnswer.Rewrite(JsonObject(call.body + ("x_first" to JsonPrimitive("yes"))))
                    },
                    spec("second-req", HookMoment.REQUEST, 1) { call ->
                        HookAnswer.Rewrite(JsonObject(call.body + ("x_second" to JsonPrimitive("yes"))))
                    },
                )
            }
            val head = rig.head(listOf(advisorCap()), workers = RigWorkers(hooks = hooks, tools = modeToolsPort()))

            rig.send(head, Turn("s1", opening("Fix the bug")))

            val body = Json.parseToJsonElement(rig.provider.single()).jsonObject
            assertEquals("astra-small", body.getValue("model").jsonPrimitive.content)
            val toolNames = body.getValue("tools").jsonArray.map {
                it.jsonObject.getValue("name").jsonPrimitive.content
            }
            assertTrue("advisor" in toolNames, "capability tool must survive ChooseModel: $toolNames")
            assertTrue("mode_tool" in toolNames, "mode tool must survive ChooseModel: $toolNames")
            assertTrue(
                "Always follow mode guidance." in body.getValue("system").toString(),
                "mode system prompt must survive ChooseModel: ${body["system"]}",
            )
            assertEquals("yes", body.getValue("x_first").jsonPrimitive.content)
            assertEquals("yes", body.getValue("x_second").jsonPrimitive.content)
        }

    private fun spec(mode: String, moment: HookMoment, order: Int, answer: (HookCall) -> HookAnswer): HookSpec =
        HookSpec(mode, moment, order, TIMEOUT_MS, false, HookWorker.InProcess(HookRun(answer)))

    private fun modeToolsPort(): AgentToolPort = object : AgentToolPort {
        override suspend fun offer(session: AgentSession): AgentOffer = AgentOffer(
            tools = listOf(
                AgentOfferedTool(
                    name = "mode_tool",
                    description = "Mode helper tool",
                    schema = buildJsonObject { put("type", "object") },
                    label = "Calling mode tool",
                ),
            ),
            prompts = listOf("Always follow mode guidance."),
        )

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer =
            AgentToolAnswer("ok", error = false)
    }

    private fun advisorCap(): Capability = rig.capability("advisor").copy(
        call = CapabilityCalling(
            CapabilityCaller.AGENT,
            tool = CapabilityTool(
                "advisor",
                "Ask the advisor.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") { putJsonObject("question") { put("type", "string") } }
                },
            ),
        ),
    )
}

private const val TIMEOUT_MS = 5_000L
