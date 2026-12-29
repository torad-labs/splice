// On a command with two or more logins, the Playground sends as the login a real turn would use next, never the
// head's default credential: the pool's own order decides, and the login's own headers ride on top of the provider's.
package splice.app.probe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.auth.WiredAccount
import splice.auth.WiredAccountQuota
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.diagnostics.playground.PlaygroundHead
import splice.diagnostics.probe.UpstreamPlaygroundProbe
import splice.diagnostics.testing.PlaygroundFixture
import splice.upstream.CredentialHeaders
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.PoolAccount
import splice.upstream.retry.RateLimitCooldown
import java.nio.file.Path

class PlaygroundPooledLoginTest {

    private class Login(private val token: String, private val account: String) : RefreshableAuthProvider {
        override suspend fun credentials(): Credentials = Credentials.Bearer(token, accountId = account)
        override suspend fun refresh(): Credentials = credentials()
        override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
    }

    @Test
    fun `a pooled command's Playground send goes as the login the next turn would use`(@TempDir root: Path) = runTest {
        val one = Login("one-token", "one-account")
        val two = Login("two-token", "two-account")
        val logins = listOf(
            WiredAccount("one", true, one, WiredAccountQuota(root.resolve("one.json"))),
            WiredAccount(
                "two",
                false,
                two,
                WiredAccountQuota(root.resolve("two.json")),
                extraHeaders = CredentialHeaders { mapOf("x-synthetic-login" to "two") },
            ),
        )
        fun pool(signedIn: Boolean) = AccountPool(
            logins.map { login ->
                PoolAccount(
                    label = login.label,
                    primary = login.primary,
                    auth = login.auth,
                    quota = AccountQuotaSource { null },
                    cooldown = RateLimitCooldown(ElapsedClock { 0L }),
                    credentialPresent = signedIn,
                    extraHeaders = login.extraHeaders,
                )
            },
            WallClock { System.currentTimeMillis() },
        ).also { it.order = listOf("two", "one") }
        val registry = registered(root).also { it.logins("claudex", pool(signedIn = true), logins) }
        var sent: HttpRequestData? = null
        val engine = MockEngine { request ->
            sent = request
            respond(content = "{}", status = HttpStatusCode.OK)
        }

        engine.use {
            HttpClient(engine).use { client ->
                val probe = UpstreamPlaygroundProbe(registry, client)
                val outcome = probe.run(PlaygroundHead("claudex", one), "hi", null)

                val request = requireNotNull(sent)
                assertEquals("Bearer two-token", request.headers["Authorization"], "the next turn's login")
                val provider = requireNotNull(registry["claudex"])
                provider.extraHeaders(two.credentials()).forEach { (name, value) ->
                    assertEquals(value, request.headers[name], "the provider's own header $name for that login")
                }
                assertEquals("two", request.headers["x-synthetic-login"], "the login's own headers ride on top")
                val echoed = PlaygroundFixture.reply(outcome).request.jsonObject
                assertEquals("two", echoed["account"]?.jsonPrimitive?.content)

                // With every login of the pool signed out, the send says so and never goes as the default login.
                sent = null
                registry.logins("claudex", pool(signedIn = false), logins)
                val closed = PlaygroundFixture.failure(probe.run(PlaygroundHead("claudex", one), "hi", null))
                assertTrue("no login of 'claudex' can serve" in closed.message, closed.message)
                assertNull(sent, "nothing was sent")
            }
        }
    }
}
