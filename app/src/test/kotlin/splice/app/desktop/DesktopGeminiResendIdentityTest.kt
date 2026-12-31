package splice.app.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class DesktopGeminiResendIdentityTest : GeminiTransportFixture() {
    @Test
    fun `changing only billing attribution does not start another automatic retry cycle`() =
        chat { desktop, agy ->
            val request = listOf("Which build is live?")
            fun send(checksum: String, rule: String): Reply {
                val billing = "x-anthropic-billing-header: cc_version=2.1.358; cc_entrypoint=sdk-cli; cch=$checksum;"
                return desktop.send(request, blocks = listOf(billing, rule), stream = false)
            }

            fun status(reply: Reply): Int {
                assertEquals("", reply.rest())
                return reply.status
            }

            val first = send("ab123", "Use staging")
            agy.givesUp(0, 0, "Internal error")
            assertEquals(529, status(first))
            assertEquals(400, status(send("cd456", "Use staging")))
            assertEquals(529, status(send("cd456", "Use production")))
        }
}
