package splice.oauth

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.provider.grok.GrokOAuth
import java.nio.file.Files
import java.nio.file.Path

class GrokLoginPersistShapeTest {
    @Test
    fun `the grok on-disk shape, token under tokens, is a sign-in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val json = GrokOAuth().grokAuthJsonFromTokenResponse(
            """{"access_token":"tok_grok","refresh_token":"r","expires_in":3600}""",
            fallbackRefresh = null,
            nowMs = 1_000L,
            nowIso = "2026-09-01T00:00:00Z",
        ).toString()
        val (ok, printed) = SignInPersistence().persistWithOutput(authPath, json)
        assertTrue(ok, "the real grok builder's output must count as signed in: $printed")
        assertTrue(Files.readString(authPath).contains("tok_grok"))
    }
}
