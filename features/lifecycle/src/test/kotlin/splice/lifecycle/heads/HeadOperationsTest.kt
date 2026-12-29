package splice.lifecycle.heads

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
class HeadOperationsTest {
    @Test
    fun `a stop stops the head, answers its live status and is audited`() = testApplication {
        val target = RecordingTarget(running = true)
        val audited = mutableListOf<String>()
        val operations = operations(audited, target)
        application {
            routing {
                post("/api/heads/{head}/{action}") { operations.action(call) }
            }
        }

        val response = client.post("/api/heads/claudex/stop")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("{\"running\":false,\"generation\":1}", response.bodyAsText())
        assertEquals(listOf("claudex:stop"), audited)
    }

    @Test
    fun `a restart replaces a running head, answers its live status and is audited`() = testApplication {
        val target = RecordingTarget(running = true)
        val audited = mutableListOf<String>()
        val operations = operations(audited, target)
        application {
            routing {
                post("/api/heads/{head}/{action}") { operations.action(call) }
            }
        }

        val response = client.post("/api/heads/claudex/restart")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("{\"running\":true,\"generation\":2}", response.bodyAsText())
        assertEquals(listOf("claudex:restart"), audited)
    }

    @Test
    fun `an unknown action is a 400 that never moves the head and audits nothing`() = testApplication {
        val target = RecordingTarget(running = true)
        val audited = mutableListOf<String>()
        val operations = operations(audited, target)
        application {
            routing {
                post("/api/heads/{head}/{action}") { operations.action(call) }
            }
        }

        val response = client.post("/api/heads/claudex/inspect")

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("{\"error\":\"unknown action\"}", response.bodyAsText())
        assertEquals(true, target.isRunning(), "an unknown action must not move the head")
        assertEquals(emptyList<String>(), audited)
    }

    @Test
    fun `a lookup refusal prevents a stop effect and its audit`() = testApplication {
        val audited = mutableListOf<String>()
        val operations = HeadOperations(
            HeadResolver { call, _ ->
                call.respondText(
                    "{\"error\":\"unknown head\"}",
                    ContentType.Application.Json,
                    HttpStatusCode.NotFound,
                )
                null
            },
            HeadAudit { name, _ -> audited.add(name) },
        )
        application {
            routing {
                post("/api/heads/{head}/{action}") { operations.action(call) }
            }
        }

        val response = client.post("/api/heads/missing/stop")

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("{\"error\":\"unknown head\"}", response.bodyAsText())
        assertEquals(emptyList<String>(), audited)
    }

    @Test
    fun `the log route answers the resolved head's tail, blank lines dropped`() = testApplication {
        val target = RecordingTarget(running = true, logs = listOf("first", "", "second"), path = "/logs/codex.log")
        val operations = operations(mutableListOf(), target)
        application {
            routing {
                get("/api/logs/{head}") { operations.logsJson(call, 42) }
            }
        }

        val response = client.get("/api/logs/claude-codex")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(
            "{\"key\":\"claude-codex\",\"path\":\"/logs/codex.log\",\"lines\":[\"first\",\"second\"]}",
            response.bodyAsText(),
        )
        assertEquals(42, target.tailAsked, "the route asks for the tail it was given")
    }

    @Test
    fun `the log route sends each line as one JSON string, escapes and non-ASCII byte for byte`() = testApplication {
        val lines = listOf("say \"hi\" \\ back", "tab\there", "\u0001ctl", "", "é … 😀")
        val target = RecordingTarget(running = true, logs = lines, path = "/logs/codex.log")
        val operations = operations(mutableListOf(), target)
        application {
            routing {
                get("/api/logs/{head}") { operations.logsJson(call, 10_000) }
            }
        }

        val response = client.get("/api/logs/claude-codex")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()?.match(ContentType.Application.Json) == true, "${response.contentType()}")
        val body = """{"key":"claude-codex","path":"/logs/codex.log",""" +
            """"lines":["say \"hi\" \\ back","tab\there","\u0001ctl","é … 😀"]}"""
        assertEquals(body, String(response.bodyAsBytes(), Charsets.UTF_8), "the body's UTF-8 bytes")
    }

    @Test
    fun `lists every supplied head snapshot in registry order`() = testApplication {
        val listHeads = ListHeads(
            HeadStatusListing {
                listOf(
                    buildJsonObject { put("key", "codex") },
                    buildJsonObject { put("key", "kimi") },
                )
            },
        )
        application {
            routing {
                get("/api/heads") { listHeads.handle(call) }
            }
        }

        val response = client.get("/api/heads")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(
            "{\"heads\":[{\"key\":\"codex\"},{\"key\":\"kimi\"}],\"providers\":[]}",
            response.bodyAsText(),
        )
    }

    private fun operations(audited: MutableList<String>, target: HeadTarget): HeadOperations = HeadOperations(
        HeadResolver { _, _ -> target },
        HeadAudit { name, action -> audited.add("$name:$action") },
    )

    private class RecordingTarget(
        private var running: Boolean,
        private val logs: List<String> = emptyList(),
        private val path: String = "",
    ) : HeadTarget {
        var tailAsked: Int = 0
            private set

        /** Which run of the head this is: a start leaves a running head alone, a restart always replaces it. */
        private var generation = if (running) 1 else 0

        fun isRunning(): Boolean = running

        override suspend fun start() {
            if (!running) generation++
            running = true
        }

        override suspend fun stop() {
            running = false
        }

        override suspend fun restart() {
            generation++
            running = true
        }

        override fun status(): JsonObject = buildJsonObject {
            put("running", running)
            put("generation", generation)
        }

        override fun tailLogs(tail: Int): List<String> {
            tailAsked = tail
            return logs
        }

        override fun logPath(): String = path
    }
}
