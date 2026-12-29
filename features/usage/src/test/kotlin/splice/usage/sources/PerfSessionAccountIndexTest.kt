package splice.usage.sources

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.ChangeClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.JsonlAppendProof
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND

class PerfSessionAccountIndexTest {
    @TempDir
    lateinit var home: Path

    /** The account one session ran on, read the way the Sessions page reads a batch of them. */
    private fun PerfRowsFileSource.account(session: String): String? = sessionAccounts(setOf(session)).accounts[session]

    private fun row(ts: Long, session: String, account: String): String =
        """{"ts":$ts,"outcome":"ok","session_id":"$session","account":"$account"}"""

    /** Reads a line's facts with field names of its own, as one source does. */
    private fun decoder(): PerfLineDecode {
        val rows = PerfRowDecode(PerfFieldNames(1024))
        return PerfLineDecode { raw ->
            val parsed = rows.decode(raw).getOrThrow()
            PerfCachedLine(
                parsed.row,
                parsed.numericBytes,
                null,
                PerfModelHint.UNSEEN,
                PerfDropsHint(false, null),
                false,
            )
        }
    }

    @Test
    fun `restart seed selects newest known full session identity despite delayed append order`() {
        val file = home.resolve("perf.jsonl")
        Files.writeString(
            file,
            listOf(
                row(10, "shared-prefix-a", "older"),
                row(30, "shared-prefix-a", "newest"),
                row(20, "shared-prefix-a", "delayed"),
                row(40, "shared-prefix-b", "other"),
                row(50, "shared-prefix-a", "?"),
                row(60, "shared-prefix-a", "claude-code"),
                """{"ts":70,"session_id":"shared-prefix-a"}""",
                """{"ts":"80","session_id":"shared-prefix-a","account":"invalid"}""",
                """{"ts":90,"session":"shared-prefix","account":"short-tag"}""",
            ).joinToString("\n", postfix = "\n"),
        )
        val source = PerfRowsFileSource(file)
        assertEquals("newest", source.account("shared-prefix-a"))
        assertEquals("other", source.account("shared-prefix-b"))
        assertNull(source.account("shared-prefix"))
        assertNull(source.account("absent"))
        val decoded = source.parsedLines
        repeat(20) {
            assertEquals("newest", source.account("shared-prefix-a"))
            assertNull(source.account("absent"))
        }
        assertEquals(decoded, source.parsedLines, "unchanged listings never decode history again")
    }

    @Test
    fun `a requested older session is not reported unknown merely because newer sessions filled the index`() {
        val file = home.resolve("perf.jsonl")
        Files.newBufferedWriter(file).use { writer ->
            repeat(4_097) { i ->
                writer.append(row(i.toLong(), "session-$i", "account-$i")).append('\n')
            }
        }
        assertEquals("account-0", PerfRowsFileSource(file).account("session-0"))

        // An index with room for one long account name keeps its limit when the other session's account comes too.
        val asked = setOf("first", "second")
        val named = "a".repeat(60_000)
        val two = home.resolve("two-perf.jsonl")
        Files.writeString(two, row(10, "first", named) + "\n")
        val roomy = PerfSessionAccountIndex()
        PerfRowsFileSource(two, sessionAccounts = roomy).sessionAccounts(asked)
        Files.writeString(two, row(20, "second", "other") + "\n", APPEND)
        val tight = PerfSessionAccountIndex(limitBytes = roomy.retainedBytes)
        val held = PerfRowsFileSource(two, sessionAccounts = tight).sessionAccounts(asked)
        assertEquals(mapOf("first" to named), held.accounts)
        assertTrue(tight.retainedBytes <= roomy.retainedBytes, "${tight.retainedBytes} of ${roomy.retainedBytes}")
    }

    @Test
    fun `equal timestamp ties prefer the later row and the newer generation`() {
        val file = home.resolve("perf.jsonl")
        Files.writeString(file.resolveSibling("perf.jsonl.1"), row(10, "session", "old-generation") + "\n")
        Files.writeString(
            file,
            row(10, "session", "first-current") + "\n" + row(10, "session", "last-current") + "\n",
        )
        val source = PerfRowsFileSource(file)
        assertEquals("last-current", source.account("session"))
        JsonlSink.appendLine(file, row(10, "session", "appended-current"))
        assertEquals("appended-current", source.account("session"))
    }

    @Test
    fun `product appends index only the new span and retain a newer known identity`() {
        val file = home.resolve("perf.jsonl")
        repeat(200) { JsonlSink.appendLine(file, row(it.toLong(), "session", "initial")) }
        assertTrue(AsyncFileIo.awaitFile(file))
        val source = PerfRowsFileSource(file)
        assertEquals("initial", source.account("session"))
        val seeded = source.parsedLines
        JsonlSink.appendLine(file, row(300, "session", "changed"))
        assertTrue(AsyncFileIo.awaitFile(file))
        assertEquals("changed", source.account("session"))
        assertEquals(seeded + 1, source.parsedLines, "the product receipt authorizes only the new row")
        JsonlSink.appendLine(file, row(250, "session", "delayed"))
        assertTrue(AsyncFileIo.awaitFile(file))
        assertEquals("changed", source.account("session"))
        assertEquals(seeded + 2, source.parsedLines)
    }

    @Test
    fun `same inode repair and rotation cannot lend a removed account or another head's rows`() {
        val file = home.resolve("perf.jsonl")
        Files.writeString(file, row(10, "session", "before") + "\n")
        val source = PerfRowsFileSource(file)
        assertEquals("before", source.account("session"))
        val stamp = Files.getLastModifiedTime(file)
        // a same-size repair shows only in the file's change time, which two changes inside one tick share
        ChangeClock.tickAfter(file)
        Files.writeString(file, row(10, "session", "after!") + "\n")
        Files.setLastModifiedTime(file, stamp)
        assertEquals("after!", source.account("session"), "stamp restoration is not an append proof")
        Files.move(file, file.resolveSibling("perf.jsonl.1"))
        Files.writeString(file, row(20, "session", "rotated") + "\n")
        assertEquals("rotated", source.account("session"))
        val other = home.resolve("other-perf.jsonl")
        Files.writeString(other, row(30, "session", "different-head") + "\n")
        assertEquals("different-head", PerfRowsFileSource(other).account("session"))
        assertEquals("rotated", source.account("session"))
    }

    @Test
    fun `a changed partial tail does not preserve its formerly valid identity`() {
        val file = home.resolve("perf.jsonl")
        Files.writeString(file, row(10, "session", "complete") + "\n" + row(20, "session", "partial"))
        val source = PerfRowsFileSource(file)
        assertEquals("partial", source.account("session"))
        Files.writeString(file, "garbage", APPEND)
        assertEquals("complete", source.account("session"))
    }

    @Test
    fun `bounded newest-first seed distinguishes unread older history from complete absence`() {
        val archived = home.resolve("old.jsonl")
        val current = home.resolve("perf.jsonl")
        Files.writeString(archived, row(10, "older", "old-account") + "\n")
        Files.writeString(current, row(20, "recent", "recent-account") + "\n")
        var decodedBytes = 0L
        val rows = decoder()
        val decode = PerfLineDecode { raw ->
            decodedBytes += raw.toByteArray(Charsets.UTF_8).size
            rows.decode(raw)
        }
        val index = PerfSessionAccountIndex(scanBytes = Files.size(current), scanGenerations = 1)
        val ids = setOf("older", "recent", "absent")
        val snapshot = index.accounts(ids, listOf(archived), listOf(current), decode)
        assertEquals(mapOf("recent" to "recent-account"), snapshot.accounts)
        assertTrue(decodedBytes <= Files.size(current), "the admission ceiling is decoded source bytes")
        val before = decodedBytes
        assertEquals(snapshot, index.accounts(ids, listOf(archived), listOf(current), decode))
        assertEquals(before, decodedBytes, "even unresolved older sessions do not trigger a second seed")
        val full = PerfSessionAccountIndex().accounts(ids, listOf(archived), listOf(current), decode)
        assertEquals(
            mapOf("older" to "old-account", "recent" to "recent-account"),
            full.accounts,
            "an index that reads every generation knows the older session, and no history knows the absent one",
        )
    }

    @Test
    fun `a clipped unchanged generation is reusable when the filesystem exposes no change time`() {
        val file = home.resolve("perf.jsonl")
        val first = row(10, "older", "old-account") + "\n"
        val second = row(20, "recent", "recent-account") + "\n"
        Files.writeString(file, first + second)
        val reader = PerfAccountRows(second.toByteArray(Charsets.UTF_8).size.toLong())
        val decode = decoder()
        val version = JsonlAppendProof.version(file)
        val scanned = reader.scan(
            PerfAccountRows.Generation(file, version),
            null,
            first.toByteArray(Charsets.UTF_8).size.toLong(),
            decode,
        )
        val noChangeTime = scanned.copy(version = version.copy(changed = null))
        assertTrue(reader.appendable(noChangeTime, noChangeTime), "unchanged clipped history needs no JSON reseed")
        Files.writeString(file, first + second.replace("recent-account", "mutant-account"))
        assertEquals(
            false,
            reader.appendable(noChangeTime, noChangeTime),
            "a same-sized suffix repair still needs a byte proof when stamps cannot prove it",
        )
    }
}
