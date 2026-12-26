package splice.sessions.command.peer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput

class PeerLinesTest {
    @Test
    fun `peers prints readable name, seat, stable id, session, and transport`() {
        val out = mutableListOf<String>()
        val body = Json.parseToJsonElement(
            """{"peers":[{"name":"cc-12345","peerId":"cc-12345","displayName":"docs-writer","seat":"docs-writer",""" +
                """"sessionId":"local_abc","transport":"native-pipe","alive":true,"pid":12345,"sendTo":["*"],""" +
                """"webhook":null,"inbox":{"total":0,"unread":0}}]}""",
        ).jsonObject

        PeerLines(TerminalOutput { out += it }).peers(body)

        val line = out.single()
        val expected = "docs-writer (seat: docs-writer · id: cc-12345 · session: local_abc · transport: native-pipe)"
        assertTrue(line.startsWith(expected), line)
        assertTrue("alive" in line && "pid 12345" in line, line)
    }

    @Test
    fun `status prints delivered socket receipt with timestamp`() {
        val out = mutableListOf<String>()
        val body = Json.parseToJsonElement(
            """{"msgId":"m-1","outcome":"submitted","status":"delivered",""" +
                """"receipt":{"status":"delivered","detail":"ok","at":1795300000000}}""",
        ).jsonObject

        PeerLines(TerminalOutput { out += it }).status(body)

        assertEquals(2, out.size)
        assertEquals("submitted", out[0])
        assertTrue(out[1].startsWith("delivered (ok) at "), out[1])
    }
}
