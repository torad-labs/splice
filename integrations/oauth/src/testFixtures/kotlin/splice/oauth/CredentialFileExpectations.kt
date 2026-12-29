package splice.oauth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.LogSink
import splice.upstream.credentials.AccountCredentialIdentitySource
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import java.nio.file.Files
import java.nio.file.Path

private const val POLLS = 3

/** What a pooled login says of its credential file, whichever provider reads it. [login] builds that provider
 *  over a path in [dir], writing its lines to the sink it is given. */
class CredentialFileExpectations(
    private val dir: Path,
    login: (Path, LogSink) -> RefreshableAuthProvider,
) {
    private val path = dir.resolve("credential.json")
    private val logs = mutableListOf<String>()
    private val provider = login(path, LogSink { logs.add(it) })
    private val source = provider as AccountCredentialIdentitySource

    fun seesTheFileAppear() {
        assertEquals(CredentialPresence.MISSING, source.credentialPresence())
        Files.writeString(path, "{}")
        assertEquals(CredentialPresence.PRESENT, source.credentialPresence())
    }

    suspend fun pollsQuietlyAndSaysWhyOnUse() {
        repeat(POLLS) {
            val evidence = source.credentialEvidence()
            assertNull(evidence.identity)
            assertEquals(CredentialPresence.MISSING, evidence.presence)
        }
        assertTrue(logs.isEmpty(), "missing credential polling logged: $logs")
        provider.describe()
        assertEquals(1, logs.count { it.contains("invalid_grant latch check skipped") })
        logs.clear()

        Files.createSymbolicLink(path, dir.resolve("absent-target"))
        val unknown = source.credentialEvidence()
        assertNull(unknown.identity)
        assertEquals(CredentialPresence.UNKNOWN, unknown.presence)
        assertTrue(logs.isEmpty(), "unknown credential polling logged: $logs")
        provider.describe()
        assertEquals(1, logs.count { it.contains("invalid_grant latch check skipped") })
        logs.clear()
        assertNull(provider.refresh())
        assertEquals(1, logs.count { it.contains("credential file read failed") })
    }

    fun followsTheLinkTarget() {
        val target = dir.resolve("credential-target")
        Files.createSymbolicLink(path, target)
        assertEquals(CredentialPresence.UNKNOWN, source.credentialEvidence().presence)
        assertTrue(logs.isEmpty(), "dangling symlink polling logged: $logs")

        Files.writeString(target, "{}")
        val initial = source.credentialEvidence()
        assertNotNull(initial.identity)
        assertEquals(CredentialPresence.PRESENT, initial.presence)

        Files.writeString(target, "{\"replacement\":true}")
        val replacement = source.credentialEvidence()
        assertNotNull(replacement.identity)
        assertNotEquals(initial.identity, replacement.identity)
        assertEquals(CredentialPresence.PRESENT, replacement.presence)
        assertTrue(logs.isEmpty(), "symlink credential polling logged: $logs")
    }
}
