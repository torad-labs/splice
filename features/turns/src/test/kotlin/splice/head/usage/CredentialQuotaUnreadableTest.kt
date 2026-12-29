// Splice keeps each login's own plan reading in a file. When the folder of those files cannot be entered, the reading
// is unknown and the log says it could not be read. A check whether the file exists answers no there too, so splice took
// the reading for one that was never made and said nothing.
package splice.head.usage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.head.headDeps
import splice.head.quotaFor
import splice.head.scripted.reply
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

class CredentialQuotaUnreadableTest {
    @Test
    fun `a login's reading in a folder that cannot be entered is said to be unreadable`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val folder = Files.createDirectory(tmp.resolve("logins"))
        val said = CopyOnWriteArrayList<String>()
        val files = CredentialQuotaFiles(folder.resolve("quota.json"), LogSink { said += it })
        val quota = QuotaTracker(tmp.resolve("quota.json"), hooks = QuotaHooks(credentialListener = files))
        val resetSeconds = System.currentTimeMillis() / 1_000 + 3_600
        val answer = { used: String ->
            reply {
                header("anthropic-ratelimit-unified-5h-utilization", used)
                header("anthropic-ratelimit-unified-5h-reset", resetSeconds.toString())
                responsesAnswer("Done.")
            }
        }
        try {
            withBookedHead(headDeps(tmp).copy(quotaBundle = quotaFor(quota, null))) {
                provider.script(answer("0.50"), answer("0.60"))
                turn()
                assertEquals(emptyList<String>(), said, "a login with no reading yet is no trouble")
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rw-------"))
                turn()
            }
            assumeFalse(Files.isExecutable(folder), "this user enters any folder (root does)")
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        }

        assertEquals(1, said.count { "credential observation unreadable" in it }, "$said")
        val key = folder.listDirectoryEntries("quota-*.json").single().name.removePrefix("quota-").removeSuffix(".json")
        assertFalse(said.any { key in it }, "the login's private key is in no line: $said")
    }
}
