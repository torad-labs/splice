package splice.server.ledger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant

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
        val lock = state.resolve("ledger.jsonl.writers.lock")
        assertEquals(0L, Files.size(lock))
        if (Files.getFileStore(state).supportsFileAttributeView("posix")) {
            val ownerOnly = PosixFilePermissions.fromString("rw-------")
            assertEquals(ownerOnly, Files.getPosixFilePermissions(file))
            assertEquals(ownerOnly, Files.getPosixFilePermissions(lock))
        }
        // A fully written JSON object without LF is not a committed row. The next append can leave
        // the file at its previous size, so a reader cannot cache the size of an incomplete tail.
        Files.writeString(file, predecessor.line(row) + " ", APPEND)
        assertEquals(listOf(row), all(successor))
        assertEquals(listOf(row), all(successor))

        predecessor.add(row)
        assertEquals(listOf(row, row), all(successor))
        assertEquals(listOf(row, row), all(successor))
        assertEquals(listOf(row, row), all(UsageLedger(file, Dispatchers.IO)))
    }

    private suspend fun all(ledger: UsageLedger): List<LedgerRow> = ledger.between(Instant.EPOCH, Instant.MAX)
}
