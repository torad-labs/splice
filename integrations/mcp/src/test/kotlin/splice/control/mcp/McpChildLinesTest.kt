package splice.control.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val LIMIT = 100

class McpChildLinesTest {
    private val large = "x".repeat(10_000)

    @Test
    fun `an answer over the limit names the call it was for, in every member order servers write`() {
        val answers = listOf(
            """{"jsonrpc":"2.0","id":7,"result":{"text":"$large","id":9}}""",
            """{"id": 7, "result": {"text": "$large"}, "jsonrpc": "2.0"}""",
            """{"id":7,"jsonrpc":"2.0","result":{"text":"$large","id":9}}""",
            """{"jsonrpc":"2.0","result":{"id":9,"text":"$large"},"id":7}""",
            """{"result":{"id":9,"text":"$large"},"jsonrpc":"2.0","id":7}""",
            """{"error":{"code":1,"message":"$large"},"id":7,"jsonrpc":"2.0"}""",
        )
        for (answer in answers) assertEquals(7L, oversized(answer).answered(), answer.take(LIMIT))
    }

    @Test
    fun `a line over the limit that is no answer to a call names none`() {
        val others = listOf(
            """{"jsonrpc":"2.0","id":7,"method":"sampling/createMessage","params":{"text":"$large"}}""",
            """{"method":"notifications/message","params":{"data":"$large"},"jsonrpc":"2.0"}""",
            """{"jsonrpc":"2.0","result":{"text":"$large","id":7}}""",
        )
        for (other in others) assertNull(oversized(other).answered(), other.take(LIMIT))
    }

    @Test
    fun `the lines around one over the limit are read whole`() {
        // forty characters of three bytes each: the limit is of bytes, as the hub's holder counts them
        val wide = "\u20ac".repeat(40)
        val lines = McpChildLines("first\r\n$large\n$wide\nlast".byteInputStream(), LIMIT)
        assertEquals(McpChildFrame.Line("first"), lines.next())
        assertTrue(lines.next() is McpChildFrame.Oversized)
        assertTrue(lines.next() is McpChildFrame.Oversized)
        assertEquals(McpChildFrame.Line("last"), lines.next())
        assertNull(lines.next())
    }

    private fun oversized(line: String): McpChildFrame.Oversized =
        McpChildLines("$line\n".byteInputStream(), LIMIT).next() as McpChildFrame.Oversized
}
