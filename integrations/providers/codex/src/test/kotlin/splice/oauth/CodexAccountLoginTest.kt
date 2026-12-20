package splice.oauth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.AuthKind
import splice.oauth.codex.LoginCodex
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class CodexAccountLoginTest {
    @TempDir
    lateinit var dir: Path

    private fun persist(path: Path, authJson: String, account: OAuthLoginAccount): Boolean =
        SignInPersistence().persist(path, authJson, account)

    @Test
    fun `codex auto persistence records the collision suffix after token shaping`() {
        val primary = dir.resolve("codex.json")
        Files.writeString(primary, "{}")
        val account = requireNotNull(LoginCodex().spec("codex", primary, "auto").account)
        val claims = """
            {"https://api.openai.com/auth":{
              "chatgpt_account_id":"private-account-id","chatgpt_plan_type":"Plus"
            }}
        """.trimIndent()
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())
        val token = "header.$payload.signature"
        val authJson = """{"tokens":{"access_token":"$token","account_id":"private-account-id"}}"""
        val expected = OAuthAccountLabels.chatGpt("Plus", "private-account-id")
        val persisted = "$expected-2"
        val pool = OAuthAccountFiles().poolDir(AuthKind.ChatgptOAuth, primary)
        Files.createDirectories(pool)
        Files.writeString(pool.resolve("$expected-quota.json"), "{}")

        assertTrue(persist(primary, authJson, account))
        assertTrue(Files.exists(pool.resolve("$persisted.json")))
        assertFalse(Files.exists(pool.resolve("$expected.json")))
        assertFalse(Files.exists(pool.resolve("auto.json")))
        assertFalse(expected.contains("private-account-id"))
        assertEquals(persisted, account.persistedLabel())
    }
}
