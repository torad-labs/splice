// NEW: the rounds `splice trace` prints for a turn still running are the rounds its attempts name, not how many
// attempts it made: one round sent twice is one round.
package splice.head.trace

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private const val OPEN_TURN = "open-turn"

class TraceOpenRoundsTest {
    /** One attempt record of [OPEN_TURN]; [round] is its `round` field, comma and all, or nothing. */
    private fun attempt(number: Int, round: String): String =
        """{"kind":"attempt","turn":"$OPEN_TURN","ts":${1_789_725_600_000L + number},"head":"claudex",""" +
            """"session":"s1",""" +
            """"model":"gpt-6-sol",$round"attempt":$number,"transport":"http","request":{"headers":{},"body":"{}",""" +
            """"truncated":false},"durationMs":40}"""

    /** The line `splice trace claudex` prints for the turn whose attempts are [records]. */
    private fun printed(tmp: Path, vararg records: String): String {
        val dir = Files.createDirectories(tmp.resolve("trace"))
        Files.writeString(dir.resolve("claudex-2026-09-18.jsonl"), records.joinToString("") { "$it\n" })
        val process = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp",
            System.getProperty("java.class.path"),
            CensusHeapProbe::class.java.name,
            "verb",
            dir.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val table = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), table)
        return table.lines().single { OPEN_TURN in it }
    }

    @Test
    fun `an open turn whose one round was sent twice shows one round and two attempts`(@TempDir tmp: Path) {
        val line = printed(tmp, attempt(1, """"round":1,"""), attempt(2, """"round":1,"""))
        assertTrue("(open)  rounds=1 attempts=2" in line, line)
    }

    @Test
    fun `an open turn whose attempts name no round shows its rounds as unknown`(@TempDir tmp: Path) {
        val line = printed(tmp, attempt(1, ""), attempt(2, ""))
        assertTrue("(open)  rounds=- attempts=2" in line, line)
    }
}
