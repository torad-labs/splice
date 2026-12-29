// Splice keeps at most 128 files of request evidence. A folder that is exactly full still has room for one more line in
// a file it already holds, but each such line deleted the oldest file as if it were to be the 129th: a daemon started
// over a full folder threw its history away a file per line.
package splice.head.perf

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.head.headDeps
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path

class EvidenceSegmentBoundTest {
    @Test
    fun `lines added to a file the folder already holds delete no other file`(@TempDir tmp: Path) = runBlocking {
        val folder = Files.createDirectory(tmp.resolve("evidence"))
        val before = (1 until RequestEvidenceProofFormat.MAX_PROOF_PREFIXES).map { number ->
            val id = number.toString().padStart(12, '0')
            Files.writeString(folder.resolve("evidence-other-$number-00000000-0000-0000-0000-$id.jsonl"), "{}\n")
        }
        val files = RequestEvidenceFiles(folder)
        val recorder = PerfRecorder(
            PerfIdentity("boot", "build", "version", "config"),
            files.forHead("booked"),
            ElapsedClock { MonoClock.nowMs() },
            WallClock(System::currentTimeMillis),
        )
        val deps = headDeps(tmp)
        val captures = deps.stores.captures.copy(observations = recorder)

        // The first line of the first turn starts the 128th file, and every line after it goes to that file.
        withBookedHead(deps.copy(stores = deps.stores.copy(captures = captures))) { repeat(2) { turn() } }
        files.close()

        val gone = before.filterNot { Files.exists(it) }
        assertEquals(emptyList<Path>(), gone, "every file from before the turns is still there")
        val own = Files.list(folder).use { all ->
            all.filter { RequestEvidenceFormat.headOf(it.fileName.toString()) == "booked" }.toList()
        }
        assertEquals(1, own.size, "both turns are in one file: $own")
        assertEquals(2, Files.readAllLines(own.single()).count { "REQUEST_FINISHED" in it })
        val retention = Json.decodeFromString<RequestEvidenceRetention>(
            Files.readString(folder.resolve(RequestEvidenceFormat.RETENTION_FILE)),
        )
        assertEquals(0L, retention.expiredSegments)
    }
}
