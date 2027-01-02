// A mode's tool on the Antigravity door, where the vendor's agent owns the loop and calls the tool over MCP: what
// the model is offered and reads back, through a handover, and at the tool's time limit.
package splice.app.desktop

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.capability.ToolLimits
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.util.concurrent.TimeUnit

class DesktopDoorAntigravityToolTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Gemini sees the hooked tool and reads its answer without a client tool turn`() =
        UserHome.within(tempDir.resolve("home-mode")) {
            testApplication {
                buildHarness(mode = GeminiTestMode(tempDir)).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    suspend fun ask(session: String, tool: String = "Read") = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(SESSION_HEADER, session)
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                """"tools":[{"name":"$tool","input_schema":{"type":"object"}}],""" +
                                """"messages":[{"role":"user","content":"check-mode"}]}""",
                        )
                    }

                    val events = ask("alpha").bodyAsText()
                    assertTrue("notice-alpha:answer-alpha" in events, events)
                    assertTrue("tool_use" !in events && "event: message_stop" in events, events)
                    for (session in listOf("denied", "remove")) {
                        val hidden = ask(session).bodyAsText()
                        assertTrue("not-offered" in hidden && "tool_use" !in hidden, hidden)
                    }
                    val clientTool = ask("client", "mcp__example__read").bodyAsText()
                    assertTrue("tool_use" in clientTool && "answer-client" !in clientTool, clientTool)
                    assertEquals(HttpStatusCode.BadRequest, ask("refuse").status)
                }
            }
        }

    // Jan 1, 2027: a door tool's handler ran in the scope the daemon ends with its background work. A handover closes
    // that work while the chats it keeps still answer, so a kept reply's next call of the tool was cancelled there.
    @Test
    fun `a reply kept through a handover reads the answer of a tool it calls afterwards`() =
        UserHome.within(tempDir.resolve("home-handover")) {
            testApplication {
                val signals = Files.createDirectory(tempDir.resolve("signals"))
                buildHarness(mode = GeminiTestMode(tempDir)).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    val asked = signals.fileSystem.newWatchService()
                    signals.register(asked, ENTRY_CREATE)
                    coroutineScope {
                        val reply = async(Dispatchers.IO) {
                            client.post("/door/v1/messages") {
                                header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                                header(SESSION_HEADER, "kept")
                                contentType(ContentType.Application.Json)
                                setBody(
                                    """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                        """"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
                                        """"messages":[{"role":"user","content":"check-mode after-handover"}]}""",
                                )
                            }.bodyAsText()
                        }
                        val calling = asked.use { it.poll(30, TimeUnit.SECONDS) }
                        assertTrue(calling != null, "agy did not reach the call of the mode's tool")
                        assertTrue(harness.handOver() > 0, "the handover keeps the reply that is answering")
                        Files.createFile(signals.resolve("handed-over"))
                        val events = reply.await()
                        assertTrue("notice-kept:answer-kept" in events, events)
                        assertTrue("tool_use" !in events && "event: message_stop" in events, events)
                    }
                }
            }
        }

    // Where the vendor's agent owns the loop a mode's tool has the mode's time limit too (docs/specs/harness.md,
    // decision 14). The handler here waits for what never comes: the model reads that it did not answer, and the
    // handler is interrupted, so the thread it blocked comes back.
    @Test
    fun `a door tool that never answers is given up at its mode's time limit, and its handler is interrupted`() =
        UserHome.within(tempDir.resolve("home-slow")) {
            testApplication {
                val mode = GeminiTestMode(tempDir, ToolLimits(timeoutS = 1))
                buildHarness(mode = mode).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }

                    val events = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(SESSION_HEADER, "slow")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                """"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
                                """"messages":[{"role":"user","content":"check-mode slow-tool"}]}""",
                        )
                    }.bodyAsText()

                    assertTrue("example: read did not answer within its time limit of 1 s" in events, events)
                    assertTrue("event: message_stop" in events, events)
                    val ended = mode.waited.get(10, TimeUnit.SECONDS)
                    assertTrue(ended.startsWith("interrupted"), "the handler was not interrupted: it $ended")
                }
            }
        }

    private suspend fun buildHarness(mode: GeminiTestMode): AntigravityDoorHarness =
        AntigravityDoorRig(tempDir).harness(mode = mode)
}
