package splice.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SseFramingTest {
    @Test
    fun `framing constants and formatters produce exact SSE wire text`() {
        val format = SseFrameFormat()
        assertEquals("\n\n", SseFraming.FRAME_SUFFIX)
        assertEquals(": keepalive\n\n", SseFraming.KEEPALIVE_COMMENT)
        assertEquals(": ping\n\n", SseFraming.PING_COMMENT)
        assertEquals(SseFraming.KEEPALIVE_COMMENT, format.comment("keepalive"))
        assertEquals(SseFraming.PING_COMMENT, format.comment("ping"))
        assertEquals("event: resync\ndata: {}\n\n", format.event("resync", "{}"))
    }
}
