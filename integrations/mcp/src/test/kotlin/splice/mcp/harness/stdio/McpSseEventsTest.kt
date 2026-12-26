package splice.mcp.harness.stdio

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.StringReader

class McpSseEventsTest {
    @Test
    fun `an SSE event the stream cut off is not dispatched, and an empty event name is a message`() {
        val events = McpSseEvents(BufferedReader(StringReader("event:\ndata: {\"a\":1}\n\ndata: {\"cut\":true}")))
        assertEquals(McpSseEvent("message", "{\"a\":1}"), events.next())
        assertNull(events.next(), "an event with no closing blank line never reaches the client")
    }
}
