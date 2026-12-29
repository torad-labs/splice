// What the probe concludes from replies a real runtime can send over HTTP: bodies that are half-formed, spelled
// another valid way, or claim more than the model allows.
package splice.upstream.local

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.transport.JdkLocalHttp
import java.net.InetAddress
import java.net.InetSocketAddress

private const val OLLAMA_VERSION = """{"version":"0.30.5"}"""
private const val ONE_MODEL = """{"data":[{"id":"m"}]}"""

class LocalRuntimeRepliesTest {

    @Test
    fun `the live probe reads compact and multi-line events and counts bytes`() {
        val call = """{"choices":[{"delta":{"tool_calls":[{"function":{"name":"ping"}}]}}]}"""
        val split = call.replaceFirst("[{", "[\ndata:{")
        listOf("data:$call\n\ndata:[DONE]\n\n", "data:$split\n\ndata:[DONE]\n\n").forEach { body ->
            runtime(mapOf("/v1/chat/completions" to body)) { probe ->
                val live = probe.live("m")
                assertTrue(live.streams && live.toolCalls, "$body read as ${live.detail}")
            }
        }
        runtime(mapOf("/v1/chat/completions" to """{"x":"é"}""")) { probe ->
            assertTrue("(10 bytes)" in probe.live("m").detail, probe.live("m").detail)
        }
        runtime(mapOf("/v1/chat/completions" to "é"), status = 400) { probe ->
            assertTrue("2 bytes" in probe.live("m").detail, probe.live("m").detail)
        }
    }

    @Test
    fun `a loaded model that is not an object leaves the other loaded models readable`() {
        val routes = mapOf(
            "/api/version" to OLLAMA_VERSION,
            "/v1/models" to ONE_MODEL,
            "/api/ps" to """{"models":[null,{"name":"m","context_length":4096}]}""",
            "/api/show" to "{}",
        )
        runtime(routes) { probe ->
            assertEquals(4096L, probe.listed()?.single()?.contextLength)
        }
    }

    @Test
    fun `a model list that cannot be read is no list, and an empty one is empty`() {
        listOf("""{"data":[1]}""", """{"error":"starting"}""").forEach { body ->
            runtime(mapOf("/v1/models" to body)) { probe -> assertNull(probe.listed(), body) }
        }
        listOf("""{"data":[]}""", """{"data":null}""").forEach { body ->
            runtime(mapOf("/v1/models" to body)) { probe ->
                assertEquals(emptyList<LocalModel>(), probe.listed(), body)
            }
        }
    }

    @Test
    fun `only Ollama serves an untagged id by its latest tag`() {
        runtime(mapOf("/v1/models" to """{"data":[{"id":"m:latest","max_model_len":8192}]}""")) { probe ->
            val vllm = checkNotNull(probe.detect())
            val listed = checkNotNull(probe.models(vllm))
            val verdict = probe.validate(mapOf("m" to 4096L), listed, vllm.kind).single()
            assertFalse(verdict.ok, "vLLM answers 404 for m: ${verdict.reason}")
        }
    }

    @Test
    fun `an unloaded model's num_ctx claims no more than its card allows`() {
        val routes = mapOf(
            "/api/version" to OLLAMA_VERSION,
            "/v1/models" to ONE_MODEL,
            "/api/show" to """{"parameters":"num_ctx 32768","model_info":{"m.context_length":8192}}""",
        )
        runtime(routes) { probe ->
            val listed = checkNotNull(probe.listed())
            assertEquals(8192L, listed.single().contextLength)
            assertFalse(probe.validate(mapOf("m" to 16384L), listed).single().ok)
        }
    }

    private fun LocalRuntimeProbe.listed(): List<LocalModel>? = models(checkNotNull(detect()))

    /** Runs [check] against a runtime on a real socket that answers [routes] with [status], and 404 elsewhere. */
    private fun runtime(routes: Map<String, String>, status: Int = 200, check: (LocalRuntimeProbe) -> Unit) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val body = routes[it.requestURI.path]
                val bytes = body.orEmpty().toByteArray()
                it.sendResponseHeaders(if (body == null) 404 else status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            check(LocalRuntimeProbe("http://127.0.0.1:${server.address.port}/v1", JdkLocalHttp()))
        } finally {
            server.stop(0)
        }
    }
}
