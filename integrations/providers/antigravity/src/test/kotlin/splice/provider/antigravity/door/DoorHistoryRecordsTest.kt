package splice.provider.antigravity.door

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DoorHistoryRecordsTest {
    @Test
    fun `large tool history keeps speech inline with exact results available on demand after a resume`() {
        val output = "🦦".repeat(140_000) + "result end"
        val request = Json.parseToJsonElement(
            """
            {"messages":[
              {"role":"user","content":[{"type":"tool_result","content":"obsolete"}]},
              {"role":"user","isCompactSummary":true,"content":"latest summary"},
              {"role":"assistant","content":[{"type":"text","text":"checking now"},
                {"type":"tool_use","name":"search","id":"a","input":{"value":"${"a".repeat(200)}"}}]},
              {"role":"user","content":[{"type":"tool_result","tool_use_id":"a","content":"$output"},
                {"type":"text","text":"important correction"}]},
              {"role":"assistant","content":"finished"},
              {"role":"user","content":"what changed?"}
            ]}
            """.trimIndent(),
        ).jsonObject
        val ask = DoorAgyRequestParser.parse(request, "gem-4-neon")
        val pages = DoorLongMessage(setOf("splice_read_message"))
        pages.bind(ask.transcript)
        val wire = pages.prepare(ask, fresh = true)
        assertNull(DoorPromptSize().overflow(wire, fresh = true))
        assertEquals(ask.latestUserContent, wire.latestUserContent)
        assertEquals(ask.transcript.said, wire.transcript.said)
        val prefix = requireNotNull(wire.transcript.history)
        val expectedText = listOf("latest", "checking now", "important correction", "finished", "splice_read_message_")
        for (expected in expectedText) {
            assertTrue(expected in prefix)
        }
        assertTrue("Tool search, record 1" in prefix && "Tool result, record 2" in prefix)
        assertTrue("obsolete" !in prefix && "result end" !in prefix)
        assertFalse(pages.unread())
        fun read(page: Int) = requireNotNull(
            pages.answer(
                BridgedToolCall("id", pages.tool.name, buildJsonObject { put("record", 2); put("page", page) }),
            ),
        )
        val last = Regex("record 2, pages 1-(\\d+)").find(prefix)!!.groupValues[1].toInt()
        assertTrue(read(last).text.endsWith("result end]"))
        assertTrue(read(last + 1).error)
        pages.clear()
        assertTrue(read(1).error)
        pages.bind(ask.transcript)
        val joined = (1..last).joinToString("") { read(it).text.encodeToByteArray().decodeToString() }
        assertEquals("[Tool result: $output]", joined)
    }
}
