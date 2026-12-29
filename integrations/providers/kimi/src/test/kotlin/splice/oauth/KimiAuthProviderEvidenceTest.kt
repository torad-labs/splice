package splice.oauth

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshCall
import splice.provider.kimi.KimiAuthProvider
import java.nio.file.Path

class KimiAuthProviderEvidenceTest {
    @TempDir
    lateinit var dir: Path

    private fun expectations() = CredentialFileExpectations(dir) { path, log ->
        KimiAuthProvider(path, authCacheMs = 30_000L, refreshCall = RefreshCall { error("unused") }, log = log)
    }

    @Test
    fun `pooled OAuth provider exposes conservative credential file evidence`() =
        expectations().seesTheFileAppear()

    @Test
    fun `credential polling is quiet while auth operations retain missing and unknown diagnostics`() = runTest {
        expectations().pollsQuietlyAndSaysWhyOnUse()
    }
}
