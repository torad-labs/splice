package splice.oauth

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.oauth.grok.LoginGrok
import java.nio.file.Files
import java.nio.file.Path

class GrokAccountLoginTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `grok auto label uses the next provider ordinal`() {
        val grokPrimary = dir.resolve("grok.json")
        Files.writeString(grokPrimary, "{}")
        val grok = requireNotNull(LoginGrok().spec("grok", grokPrimary, "auto").account)
        assertTrue(
            SignInPersistence().persist(
                grokPrimary,
                """{"tokens":{"access_token":"grok-secret"}}""",
                grok,
            ),
        )
        assertTrue(Files.exists(dir.resolve("grok-oauth/grok.json/grok-2.json")))
    }
}
