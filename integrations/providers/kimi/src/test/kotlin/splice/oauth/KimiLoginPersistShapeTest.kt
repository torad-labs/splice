package splice.oauth

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.provider.kimi.KimiOAuth
import java.nio.file.Files
import java.nio.file.Path

class KimiLoginPersistShapeTest {
    @Test
    fun `the kimi shape is a sign-in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val json = KimiOAuth().kimiAuthJsonFromTokenResponse(
            """{"access_token":"tok_kimi","refresh_token":"r","expires_in":3600}""",
            1_000L,
        ).toString()
        val (ok, printed) = SignInPersistence().persistWithOutput(authPath, json)
        assertTrue(ok, printed)
        assertTrue(Files.readString(authPath).contains("tok_kimi"))
    }
}
