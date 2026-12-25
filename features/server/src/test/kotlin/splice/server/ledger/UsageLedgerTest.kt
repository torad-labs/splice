// The ledger a server cannot write (docs/specs/server-mode.md, F5): it says why, keeps the row it could not write,
// and writes that row as soon as its file takes rows again, so a report read after a restart still counts it. What it
// holds in memory is the last days' rows, and a window before them is read back from its file.
package splice.server.ledger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.server.state.JournalSpan
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant

internal class UsageLedgerTest {
    @TempDir lateinit var folder: Path

    private fun row(person: String, at: String = "2026-11-16T14:00:00Z") = LedgerRow(
        at = at,
        person = person,
        device = "spk_test",
        command = "claude-team",
        route = ROUTE_MESSAGES,
        status = 200,
        outcome = "ok",
        promptTokens = 1200,
        durationMs = 40,
    )

    private fun mode(path: Path, mode: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
    }

    @Test
    fun `a row the file refuses is kept and written once the file takes rows again`() = runBlocking {
        val file = folder.resolve("ledger.jsonl")
        val ledger = UsageLedger(file, Dispatchers.IO)
        ledger.add(row("ann@example.com"))
        assertNull(ledger.unwritable())

        mode(file, "r--r--r--")
        mode(folder, "r-xr-xr-x")
        try {
            assertThrows<IOException> { runBlocking { ledger.add(row("bob@example.com")) } }
            assertNotNull(ledger.unwritable())
        } finally {
            mode(folder, "rwxr-xr-x")
            mode(file, "rw-r--r--")
        }

        assertNull(ledger.unwritable())
        val reread = UsageLedger(file, Dispatchers.IO).between(Instant.EPOCH, Instant.MAX).map { it.person }
        assertEquals(listOf("ann@example.com", "bob@example.com"), reread)
    }

    @Test
    fun `a window from months ago is read back from the file, with the rows memory still holds after it`() =
        runBlocking {
            val ledger = UsageLedger(folder.resolve("ledger.jsonl"), Dispatchers.IO)
            val march = listOf(
                row("ann@example.com", "2026-03-02T09:59:59Z"),
                row("δοκιμή@example.com", "2026-03-02T10:00:00Z"),
                row("ann@example.com", "2026-03-02T10:30:00Z"),
            )
            val november = row("bob@example.com")
            (march + november).forEach { ledger.add(it) }

            val from = Instant.parse("2026-03-02T10:00:00Z")
            assertEquals(march.drop(1), ledger.between(from, from.plusSeconds(3_600)))
            assertEquals(march.takeLast(1), ledger.between(from, from.plusSeconds(3_600), "ann@example.com"))
            assertEquals(march + november, ledger.between(Instant.EPOCH, Instant.MAX))
            assertEquals(emptyList<LedgerRow>(), ledger.between(Instant.parse("2026-05-01T00:00:00Z"), from))
        }

    @Test
    fun `a row leaves memory once the ledger is days past it, and is still counted in its hour`() {
        val index = LedgerIndex()
        index.add(row("ann@example.com", "2026-03-02T10:00:00Z"), JournalSpan(0, 100))
        index.add(row("bob@example.com"), JournalSpan(100, 200))

        assertNull(index.held(Instant.EPOCH, Instant.MAX), "March's row is still held")
        val lately = index.held(Instant.parse("2026-11-10T00:00:00Z"), Instant.MAX)
        assertEquals(listOf("bob@example.com"), lately?.map { it.person })
        val march = Instant.parse("2026-03-02T10:00:00Z")
        assertEquals(setOf(march, Instant.parse("2026-11-16T14:00:00Z")), index.counts().keys)
        assertEquals(JournalSpan(0, 100), index.span(march, march.plusSeconds(1)))
    }
}
