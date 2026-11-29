package splice.server.ledger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND

internal class LateUsageReplayTest {
    @TempDir
    lateinit var state: Path

    @Test
    fun `a successor reads identical completions once each through a torn tail and after restart`() = runBlocking {
        val file = state.resolve("ledger.jsonl")
        val predecessor = UsageLedger(file, Dispatchers.IO)
        val successor = UsageLedger(file, Dispatchers.IO)
        val row = LedgerRow(
            at = "2026-11-16T14:00:00Z",
            person = "δοκιμή@example.com",
            device = "spk_test",
            command = "claude-team",
            route = ROUTE_MESSAGES,
            status = 200,
            outcome = "ok",
            promptTokens = 600,
            durationMs = 40,
        )

        predecessor.add(row)
        Files.writeString(file, """{"person":"broken""", APPEND)
        assertEquals(listOf(row), successor.all())
        assertEquals(listOf(row), successor.all())

        predecessor.add(row)
        assertEquals(listOf(row, row), successor.all())
        assertEquals(listOf(row, row), successor.all())
        assertEquals(listOf(row, row), UsageLedger(file, Dispatchers.IO).all())
    }
}
