package splice.app.head

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.auth.HeadAccountPools
import splice.auth.ProviderHoldFiles
import splice.auth.Wired
import splice.auth.WiredAccount
import splice.auth.WiredAccountQuota
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayNow
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.OpenAiChatProvider
import splice.head.usage.QuotaTracker
import splice.storage.config.StatePaths
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.PoolAccount
import splice.upstream.credentials.Selection
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val SIX_DAYS_MS = 6L * 24 * 3_600 * 1_000

/** V4-412: a pooled head's accounts each keep their own provider hold, named by head and label, so a
 *  restart that rebuilds the pool still reads out of quota once every account is refusing. */
class PooledAccountHoldPersistenceTest {
    private val quiet = LogSink { }

    private fun wired(tmp: Path): Wired {
        val primary = PooledTestAuth()
        val catalog = ModelCatalog(
            discoveryPrefix = "claude-test--",
            models = listOf(ModelEntry("model", "Model", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
        )
        val provider = OpenAiChatProvider(
            ProviderTuning(
                name = ProviderName(key = "head", label = "Head"),
                catalog = catalog,
                pinnedModel = "model",
                auth = primary,
                locations = ProviderLocations(baseUrl = "https://example.invalid"),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            ChatQuirks("test"),
            ReasoningDisplayNow { ReasoningDisplay.TEXT },
        )
        return Wired(
            provider,
            primary,
            listOf(
                WiredAccount("primary", true, primary, WiredAccountQuota(tmp.resolve("primary-quota.json"))),
                WiredAccount("backup", false, PooledTestAuth(), WiredAccountQuota(tmp.resolve("backup-quota.json"))),
            ),
        )
    }

    private fun trackers(tmp: Path) = mapOf(
        "primary" to QuotaTracker(tmp.resolve("primary.json")),
        "backup" to QuotaTracker(tmp.resolve("backup.json")),
    )

    private fun chosen(pool: AccountPool): PoolAccount = (pool.select("s") as Selection.Chosen).account.account

    @Test
    fun `every account refusing until a known instant still reads out of quota after the pool is rebuilt`(
        @TempDir tmp: Path,
    ) {
        val state = StatePaths(baseOverride = tmp.resolve("state"))
        val wired = wired(tmp)
        val files = ProviderHoldFiles(state, quiet)
        val pools = HeadAccountPools()
        val pool = requireNotNull(pools.build(wired, trackers(tmp), files.forAccounts("head", wired)))
        listOf("primary", "backup").forEach { label ->
            pool.pin(label)
            chosen(pool).cooldown.markUnavailable(SIX_DAYS_MS)
        }
        listOf("primary", "backup").forEach {
            assertTrue(Files.exists(state.stateDir.resolve("head%$it-provider-hold.json")), it)
        }

        val rebuilt = requireNotNull(pools.build(wired, trackers(tmp), files.forAccounts("head", wired)))
        val unstored = requireNotNull(pools.build(wired, trackers(tmp)))

        // The holds keep their duration. The pool reports the first whole second at or after the earliest return.
        val holds = rebuilt.members.map { it.cooldown.providerUnavailableForMs() }
        for (hold in holds) assertTrue(hold in SIX_DAYS_MS - 60_000..SIX_DAYS_MS, "$hold")
        val remaining = rebuilt.providerResetForMs
        val earliest = rebuilt.members.minOf { it.cooldown.providerUnavailableForMs() }
        assertTrue(remaining in earliest until holds.min() + 1_000L, "pool: $remaining ms, holds: $holds")
        assertEquals(0L, unstored.providerResetForMs, "no store, no memory")
    }

    /** #528: the hold file is named by the label, so it outlived a removed login and held whoever took the label. */
    @Test
    fun `an account signed in under a removed login's label does not start out held`(@TempDir tmp: Path) {
        val state = StatePaths(baseOverride = tmp.resolve("state"))
        val wired = wired(tmp)
        val files = ProviderHoldFiles(state, quiet)
        val pools = HeadAccountPools()
        val pool = requireNotNull(pools.build(wired, trackers(tmp), files.forPool("head", wired)))
        listOf("primary", "backup").forEach { label ->
            pool.pin(label)
            chosen(pool).cooldown.markUnavailable(SIX_DAYS_MS)
        }

        // The console removes "backup" and the head starts again without it; then another account signs in under
        // that label and the head starts once more.
        files.forPool("head", wired.copy(accounts = wired.accounts.filter { it.label != "backup" }))
        val again = requireNotNull(pools.build(wired, trackers(tmp), files.forPool("head", wired)))

        assertEquals(0L, again.providerResetForMs, "the new login is not held, so the command is not out of logins")
        val held = again.members.associate { it.label to (it.cooldown.providerUnavailableForMs() > 0L) }
        assertEquals(mapOf("primary" to true, "backup" to false), held, "only the login that stayed is still held")
    }
}

private class PooledTestAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("token")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
}
