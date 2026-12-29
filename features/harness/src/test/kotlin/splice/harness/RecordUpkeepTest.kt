// How long the harness holds what it records of a session (docs/specs/harness.md, decisions 5 and 12): a month after its
// last use on disk, an hour in memory.
package splice.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.harness.threads.AgentRecords
import splice.harness.threads.CapabilityState
import splice.harness.threads.FirstTurn
import splice.harness.threads.KeptCall
import splice.harness.threads.PLACED
import splice.harness.threads.RecordUpkeep
import splice.harness.threads.ThreadRecords
import splice.upstream.LifecycleScope
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

class RecordUpkeepTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)
    private val dir: Path = tmp.resolve("records")
    private var nowMs = 0L

    @AfterEach
    fun close() = rig.close()

    /** A store's upkeep on this test's clock, whose cleaning is done when the call that found it due returns. */
    private fun upkeep() = RecordUpkeep(LifecycleScope(Dispatchers.Unconfined), ElapsedClock { nowMs }, LogSink { })

    private fun files(): List<Path> =
        Files.list(dir).use { all -> all.filter { it.toString().endsWith(".json") }.toList() }

    /** Every record as it is once no request has used it for longer than a month. */
    private fun aged(): FileTime = FileTime.from(Instant.now().minus(PAST_A_MONTH, ChronoUnit.DAYS)).also { then ->
        files().forEach { Files.setLastModifiedTime(it, then) }
    }

    @Test
    fun `what a session unused for a month had placed is forgotten, and its first turn does not come again`() =
        runBlocking {
            val brief = rig.capability("brief")
            rig.send(rig.head(listOf(brief)), Turn("old", opening("Fix the bug")))
            val record = files().single()
            assertTrue(FOUND_TEXT in Files.readString(record))
            aged()

            val head = rig.head(listOf(brief))
            rig.send(head, Turn("new", opening("Add a flag")))
            rig.awaitUntil("the old session's text leaves the disk") { FOUND_TEXT !in Files.readString(record) }
            rig.send(rig.head(listOf(brief)), Turn("old", opening("A summary of the session")))

            assertEquals(1, rig.asked.count { it.session == "old" }, "the session was seen before")
        }

    @Test
    fun `an old record that cannot be read is left as it is, and its first turn does not come again`() = runBlocking {
        val brief = rig.capability("brief")
        rig.send(rig.head(listOf(brief)), Turn("old", opening("Fix the bug")))
        val record = files().single()
        val kept = Files.readString(record)
        aged()
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("-w-------"))

        val head = rig.head(listOf(brief))
        rig.send(head, Turn("new", opening("Add a flag")))
        rig.awaitUntil("the cleaning tried the record") { rig.logs.any { "record could not be read" in it } }
        rig.send(head, Turn("new", later("Add a flag", "go on")))
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))

        assertEquals(kept, Files.readString(record))
    }

    @Test
    fun `a record is dated by its last use, so a session still going keeps what was placed`() = runBlocking {
        val brief = rig.capability("brief")
        rig.send(rig.head(listOf(brief)), Turn("s1", opening("Fix the bug")))
        val then = aged()

        rig.send(rig.head(listOf(brief)), Turn("s1", later("Fix the bug", "go on")))

        assertEquals(listOf("Fix the bug", FOUND_TEXT), firstUserTexts(rig.provider.last()))
        assertTrue(Files.getLastModifiedTime(files().single()) > then)
    }

    @Test
    fun `the calls a session unused for a month kept are removed, and a used one's stay`() {
        val call = KeptCall("key", listOf(JsonObject(emptyMap())), emptyList())
        val before = AgentRecords(dir, LogSink { }, upkeep())
        before.put("old", call)
        before.put("used", call)
        aged()

        val next = AgentRecords(dir, LogSink { }, upkeep())
        assertEquals(setOf("key"), next.of("used").keys)

        assertEquals(1, files().size)
        assertTrue(next.of("old").isEmpty())
        assertFalse(next.of("used").isEmpty())
    }

    @Test
    fun `a session that never leaves memory keeps its calls past a month`() {
        val records = AgentRecords(dir, LogSink { }, upkeep())
        records.put("s1", KeptCall("key", listOf(JsonObject(emptyMap())), emptyList()))
        records.of("s1")
        aged()

        nowMs = TimeUnit.HOURS.toMillis(1)
        records.of("s1")

        assertEquals(1, files().size)
        assertEquals(setOf("key"), records.of("s1").keys)
    }

    @Test
    fun `a thread that never leaves memory keeps what was placed past a month`() {
        val records = ThreadRecords(dir, LogSink { }, upkeep())
        val placed = CapabilityState("brief", PLACED, FOUND_TEXT)
        records.update("s1") { it.copy(first = FirstTurn.TAKEN, capabilities = listOf(placed)) }
        records.of("s1")
        aged()

        nowMs = TimeUnit.HOURS.toMillis(1)
        records.of("s1")

        val restarted = ThreadRecords(dir, LogSink { }, upkeep())
        assertEquals(listOf(placed), restarted.of("s1").capabilities)
    }

    @Test
    fun `a thread quiet for an hour leaves memory, and is read back from its file`() {
        val records = ThreadRecords(dir, LogSink { }, upkeep())
        records.update("s1") { it.copy(first = FirstTurn.TAKEN) }
        ThreadRecords(dir, LogSink { }, upkeep()).update("s1") { it.copy(first = FirstTurn.MIDWAY) }
        assertEquals(FirstTurn.TAKEN, records.of("s1").first, "memory answers while the thread is used")

        nowMs = TimeUnit.HOURS.toMillis(1)
        records.of("s2")

        assertEquals(FirstTurn.MIDWAY, records.of("s1").first)
    }
}

private const val PAST_A_MONTH = 31L
private const val FOUND_TEXT = "brief found src/main.ts:10-42."
