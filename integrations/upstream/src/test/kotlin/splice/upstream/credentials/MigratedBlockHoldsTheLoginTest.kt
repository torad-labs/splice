// NEW: a login hold another route kept is adopted by the shared pool's live login (SharedHoldMigration). A provider's
// block is on the account, so it still holds the login after its client rewrote the credential file around the same
// account; it used to be dropped there, and the next turn went to the login its provider had just refused. Driven as a
// turn is: the pool chooses, and the upstream's socket says which login was sent.
package splice.upstream.credentials

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.storage.auth.CredentialFileIdentity
import splice.upstream.failure.Replies
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.retry.SavedLoginHold
import splice.upstream.testing.OpenAiTestReplies
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostRecovery
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.posted
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

private const val AT_MS = 1_000_000L
private const val POST_MS = 60_000L
private const val REPLY_BYTES = 64

class MigratedBlockHoldsTheLoginTest {
    private val block = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "the organization's settings")
    private val before = CredentialFileIdentity(1L, 100L, "digest-before-the-rewrite")
    private val rewritten = CredentialFileIdentity(2L, 100L, "digest-after-the-rewrite")

    private class Login(private val label: String, private val file: CredentialFileIdentity) :
        RefreshableAuthProvider, AccountCredentialIdentitySource {
        override suspend fun credentials(): Credentials = Credentials.Bearer(label)
        override suspend fun refresh(): Credentials = credentials()
        override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
        override fun credentialIdentity(): CredentialFileIdentity = file
        override fun credentialAccount(): String = "account-of-$label"
    }

    private fun member(label: String) = PoolAccount(
        label = label,
        primary = label == "primary",
        auth = Login(label, rewritten),
        quota = AccountQuotaSource { null },
        cooldown = RateLimitCooldown(ElapsedClock { 0L }),
    )

    /** The login a new session's turn is sent on, once the primary has adopted [saved] from another route. */
    private fun sentAfterAdopting(saved: SavedLoginHold): String {
        val sent = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            sent += exchange.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val primary = member("primary")
            val pool = AccountPool(listOf(primary, member("backup")), WallClock { AT_MS })
            primary.adoptLoginHold(saved, AT_MS)
            val chosen = (pool.select("session") as Selection.Chosen).account.account
            val client = UpstreamClient(POST_MS, client = UpstreamTransport().defaultClient(POST_MS))
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1",
                auth = chosen.auth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiTestReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
            )
            val _ = runBlocking { client.posted(context, "{}") { it.bodyTextLimited(REPLY_BYTES) } }
        } finally {
            server.stop(0)
        }
        return sent.single()
    }

    @Test
    fun `a migrated block follows its account over a rewritten file, and no other hold does`() {
        val sameAccount = SavedLoginHold(AT_MS + 300_000L, 1, block, "account-of-primary", before)
        val anotherAccount = sameAccount.copy(account = "account-of-someone-else")
        val anotherAccountSameFile = anotherAccount.copy(identity = rewritten)
        val onTheFileAlone = SavedLoginHold(AT_MS + 300_000L, 1, identity = before)

        assertEquals("backup", sentAfterAdopting(sameAccount), "the provider blocked this account")
        assertEquals("primary", sentAfterAdopting(anotherAccount), "the blocked account has left")
        assertEquals("primary", sentAfterAdopting(anotherAccountSameFile), "two proved accounts outrank the file")
        assertEquals("primary", sentAfterAdopting(onTheFileAlone), "a new file is a new credential")
        assertEquals("backup", sentAfterAdopting(onTheFileAlone.copy(identity = rewritten)), "the refused file is held")
    }
}
