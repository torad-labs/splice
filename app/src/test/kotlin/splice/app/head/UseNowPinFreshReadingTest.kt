// NEW: a Use now pin lets go at the reading the turn being selected is the first to take. The pool used to weigh its
// pins before it read the logins again, so that turn still went to the login it had just read full, and the pin
// stayed saved until something else read the pool. With every login full the pinned one was still tried first. Pressed
// through the switch route the console posts to; the pin is read from the file a restart reads, since asking the
// console for it would itself let the pin go.
package splice.app.head

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.order.ACCOUNT_ORDER_FILE
import splice.accounts.order.ACCOUNT_PINS_FILE
import splice.accounts.order.AccountOrderStore
import splice.accounts.order.AccountPinStore
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.SwitchRoute
import splice.accounts.signin.HeadRestart
import splice.auth.HeadAccountPools
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.auth.SavedPins
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.credentials.AccountEvidenceLoads
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.PoolAccount
import splice.upstream.credentials.Selection
import splice.upstream.retry.RateLimitCooldown
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private const val COMMAND = "claude-splice"
private const val AT_S = 1_000L

class UseNowPinFreshReadingTest {
    @TempDir
    lateinit var state: Path

    private val readings = ConcurrentHashMap<String, QuotaSnapshot>()
    private val full = QuotaSnapshot(sevenDay = QuotaWindow(100.0, AT_S + 86_400L, 604_800L))

    private fun pool(loads: AccountEvidenceLoads?) = AccountPool(
        listOf("first", "pinned").map { label ->
            PoolAccount(
                label = label,
                primary = label == "first",
                auth = object : RefreshableAuthProvider {
                    override suspend fun credentials(): Credentials = Credentials.Bearer(label)
                    override suspend fun refresh(): Credentials = credentials()
                    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
                },
                quota = AccountQuotaSource { readings[label] },
                cooldown = RateLimitCooldown(ElapsedClock { 0L }),
            )
        },
        WallClock { AT_S * 1_000L },
        loads,
    )

    private fun saved(): SavedPins = AccountPinStore(state.resolve(ACCOUNT_PINS_FILE)).pins(COMMAND)

    /** Use now on the pinned login, as the console presses it. */
    private fun press(source: HeadAccountPoolSource) = testApplication {
        val head = AccountHead(
            key = COMMAND,
            auth = object : AuthProvider {
                override suspend fun credentials() = null
                override suspend fun describe() = AuthDescription(true, "claude-oauth", emptyMap())
            },
            restart = HeadRestart {},
            pool = source,
        )
        val switch = SwitchRoute(AccountHeadResolver { _, _ -> head })
        application { routing { post("/api/auth/{head}/switch") { switch.switchAccount(call) } } }
        val response = client.post("/api/auth/$COMMAND/switch") { setBody("""{"label":"pinned"}""") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("pinned", saved().head)
    }

    /** Presses Use now, lets both logins read full, and gives the login the next turn takes through [select]. */
    private fun turnThatReadsFull(pool: AccountPool, select: () -> Selection): String {
        val source = requireNotNull(
            HeadAccountPools().source(
                pool,
                COMMAND,
                AccountOrderStore(state.resolve(ACCOUNT_ORDER_FILE)),
                AccountPinStore(state.resolve(ACCOUNT_PINS_FILE)),
            ),
        )
        press(source)
        readings["first"] = full
        readings["pinned"] = full
        return (select() as Selection.Chosen).account.account.label
    }

    @Test
    fun `the turn that first reads the pinned login full goes where the pool's own policy sends it`() {
        val pool = pool(loads = null)

        val taken = turnThatReadsFull(pool) { pool.select("session") }

        assertEquals("first", taken)
        assertEquals(SavedPins(), saved(), "the pin let go at this turn, before anything else read the pool")
    }

    @Test
    fun `a turn that shares its credential reads lets the pin go at the reading it took`() {
        val owner = Job()
        AccountEvidenceLoads(CoroutineScope(owner), Dispatchers.IO).use { loads ->
            val pool = pool(loads)

            val taken = turnThatReadsFull(pool) { runBlocking { pool.awaitingEvidence.select("session") } }

            assertEquals("first", taken)
            assertEquals(SavedPins(), saved(), "the pin let go at this turn, before anything else read the pool")
        }
        owner.cancel()
    }
}
