package splice.oauth

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshCall
import splice.core.util.LogSink
import splice.provider.kimi.KimiAuthProvider
import splice.upstream.credentials.AccountCredentialIdentitySource
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import java.nio.file.Files
import java.nio.file.Path

class KimiAuthProviderEvidenceTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `pooled OAuth provider exposes conservative credential file evidence`() {
        val path = dir.resolve("kimi.json")
        val source = KimiAuthProvider(
            path,
            refreshCall = RefreshCall {
                error("unused")
            },
            authCacheMs = 30_000L,
        ) as AccountCredentialIdentitySource
        assertEquals(CredentialPresence.MISSING, source.credentialPresence())
        Files.writeString(path, "{}")
        assertEquals(CredentialPresence.PRESENT, source.credentialPresence())
    }

    @Test
    fun `credential polling is quiet while auth operations retain missing and unknown diagnostics`() = runTest {
        val path = dir.resolve("kimi.json-missing")
        val logs = mutableListOf<String>()
        val log = LogSink { logs.add(it) }
        val source = KimiAuthProvider(
            path,
            refreshCall = RefreshCall {
                error("unused")
            },
            authCacheMs = 30_000L,
            log = log,
        ) as AccountCredentialIdentitySource
        repeat(3) {
            val evidence = source.credentialEvidence()
            assertNull(evidence.identity)
            assertEquals(CredentialPresence.MISSING, evidence.presence)
        }
        assertTrue(logs.isEmpty(), "missing credential polling logged: $logs")
        (source as splice.core.auth.RefreshableAuthProvider).describe()
        assertEquals(1, logs.count { it.contains("invalid_grant latch check skipped") })
        logs.clear()

        Files.createSymbolicLink(path, dir.resolve("absent-target"))
        val unknown = source.credentialEvidence()
        assertNull(unknown.identity)
        assertEquals(CredentialPresence.UNKNOWN, unknown.presence)
        assertTrue(logs.isEmpty(), "unknown credential polling logged: $logs")
        (source as splice.core.auth.RefreshableAuthProvider).describe()
        assertEquals(1, logs.count { it.contains("invalid_grant latch check skipped") })
        logs.clear()
        assertNull((source as splice.core.auth.RefreshableAuthProvider).refresh())
        assertEquals(1, logs.count { it.contains("credential file read failed") })
    }

    @Test
    fun `symlink target creation and replacement update credential identity without poll logs`() {
        val path = dir.resolve("kimi.json-symlink")
        val target = dir.resolve("credential-target")
        val logs = mutableListOf<String>()
        val log = LogSink { logs.add(it) }
        val source = KimiAuthProvider(
            path,
            refreshCall = RefreshCall {
                error("unused")
            },
            authCacheMs = 30_000L,
            log = log,
        ) as AccountCredentialIdentitySource
        Files.createSymbolicLink(path, target)
        assertEquals(CredentialPresence.UNKNOWN, source.credentialEvidence().presence)
        assertTrue(logs.isEmpty(), "dangling symlink polling logged: $logs")

        Files.writeString(target, "{}")
        val initialIdentity = source.credentialEvidence().let {
            assertNotNull(it.identity)
            assertEquals(CredentialPresence.PRESENT, it.presence)
            it.identity
        }
        Files.writeString(target, "{\"replacement\":true}")
        val replacement = source.credentialEvidence()
        assertNotNull(replacement.identity)
        assertNotEquals(initialIdentity, replacement.identity)
        assertEquals(CredentialPresence.PRESENT, replacement.presence)
        assertTrue(logs.isEmpty(), "symlink credential polling logged: $logs")
    }
}
