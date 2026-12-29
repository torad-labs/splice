package splice.oauth

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshCall
import splice.provider.grok.GrokAuthProvider
import java.nio.file.Path

class GrokAuthProviderEvidenceTest {
    @TempDir
    lateinit var dir: Path

    private fun expectations() = CredentialFileExpectations(dir) { path, log ->
        GrokAuthProvider(path, authCacheMs = 30_000L, refreshCall = RefreshCall { error("unused") }, log = log)
    }

    @Test
    fun `pooled OAuth provider exposes conservative credential file evidence`() =
        expectations().seesTheFileAppear()

    @Test
    fun `credential polling is quiet while auth operations retain missing and unknown diagnostics`() = runTest {
        expectations().pollsQuietlyAndSaysWhyOnUse()
    }

    @Test
    fun `symlink target creation and replacement update credential identity without poll logs`() =
        expectations().followsTheLinkTarget()
}
