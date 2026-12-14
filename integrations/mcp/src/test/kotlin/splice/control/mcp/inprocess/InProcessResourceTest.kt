package splice.control.mcp.inprocess

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class InProcessResourceTest {
    private val tide = CompletableDeferred<String>()
    private val server = object : InProcessMcpServer {
        override fun tools() = JsonArray(emptyList())
        override fun resources() = JsonArray(emptyList())
        override suspend fun call(tool: String, arguments: JsonObject, session: String?) = JsonObject(emptyMap())

        override suspend fun read(uri: String, session: String?): JsonArray {
            val reading = if (session == "north") tide.await() else "high"
            return JsonArray(listOf(buildJsonObject { put("uri", uri); put("text", reading) }))
        }
    }

    @Test
    fun `while a view waits for its data a different session can read the same URI`() = runBlocking {
        val host = InProcessMcpHost { _, _, _ -> server }
        suspend fun read(id: String): String? {
            val body = """{"jsonrpc":"2.0","id":"$id","method":"resources/read","params":{"uri":"ui://map"}}"""
            return host.post("chart", id, body, null, null)?.body
        }
        val north = async(start = CoroutineStart.UNDISPATCHED) { read("north") }
        val south = read("south")
        tide.complete("low")
        assertEquals(
            """{"jsonrpc":"2.0","id":"south","result":{"contents":[{"uri":"ui://map","text":"high"}]}}""",
            south,
        )
        assertEquals(
            """{"jsonrpc":"2.0","id":"north","result":{"contents":[{"uri":"ui://map","text":"low"}]}}""",
            north.await(),
        )
    }
}
