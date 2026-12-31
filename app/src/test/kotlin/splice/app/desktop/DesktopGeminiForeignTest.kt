package splice.app.desktop

import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.util.concurrent.TimeUnit

internal class DesktopGeminiForeignTest : GeminiTransportFixture() {
    @Test
    fun `another ACP session cannot prove entry or inject text into a signed correction`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Read the draft"))
        assertEquals(listOf("Read the draft"), agy.given(0))
        val phone = SignedPhone(tempDir, desktop.gemini)
        phone.hand("now")
        assertEquals(listOf(phone.text), agy.given(1))

        injectForeignUpdate(agy.program.parent)
        // Run in order so even a false receipt leaves the visible answer independently checked.
        assertAll(
            { phone.cannotBeSettledByMod() },
            {
                agy.says(1, 2, "Edited")
                agy.ends(1, 3)
                assertEquals("Edited", reply.rest())
            },
            { phone.entered() },
            { agy.assertSingleOwner(2) },
        )
    }

    private fun injectForeignUpdate(dir: Path) {
        val foreign = """
            {"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"other-chat",
            "update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"foreign reply"}}}}
        """.trimIndent().replace("\n", "")
        val barrier = """{"jsonrpc":"2.0","id":"before-ack","method":"test/barrier","params":{}}"""
        // The shared child records the reader's refusal of this method. No genuine prompt evidence
        // is published until the reader has consumed the preceding foreign frame.
        dir.fileSystem.newWatchService().use { events ->
            dir.register(events, ENTRY_CREATE)
            listOf(foreign, barrier).forEachIndexed { index, frame ->
                val part = Files.writeString(dir.resolve("foreign.part"), "$frame\n")
                Files.move(part, dir.resolve("line.1.$index"), ATOMIC_MOVE)
            }
            while (!Files.exists(dir.resolve("observed"))) {
                val key = events.poll(20, TimeUnit.SECONDS) ?: error("ACP reader did not answer the barrier")
                key.pollEvents()
                check(key.reset())
            }
        }
    }
}
