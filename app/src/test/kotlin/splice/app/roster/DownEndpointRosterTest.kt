// A head whose list backend answers HTTP 500 from the daemon's start on: when the roster timer asks it again, and what
// the daemon's log says of the list kept from before.
package splice.app.roster

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ModelRosters
import splice.auth.EndpointModels
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val DOWN_HEAD = "hosted"
private const val DOWN_KEY_ENV = "SYNTHETIC_DOWN_API_KEY"

class DownEndpointRosterTest(@param:TempDir private val tmp: Path) {
    private val backend = ChatGptListBackend().apply { listOutage = true }
    private val daemonLog = CopyOnWriteArrayList<String>()
    private val timer = HeldBeat()
    private val heads = mapOf(
        DOWN_HEAD to ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = backend.baseUrl,
            auth = AuthConfig("api-key", env = DOWN_KEY_ENV),
            local = false,
        ),
    )

    private fun rosters(): ModelRosters {
        val log = LogSink { daemonLog += it }
        val env = EnvReader { name -> if (name == DOWN_KEY_ENV) "sk-synthetic-down-key" else null }
        val endpoint = EndpointModels(env, log)
        return ModelRosters(StatePaths(tmp), log, endpoint, ticker = timer, credentialTicker = HeldBeat())
    }

    @AfterEach
    fun stopBackend() = backend.close()

    @Test
    fun `a hosted endpoint a live default follows is asked half as often after each miss`() = runBlocking {
        val rosters = rosters()
        rosters.resolve(heads)
        val loop = launch { rosters.start(this, heads, firstModels = setOf(DOWN_HEAD)).join() }

        assertEquals(listOf(10_000L, 20_000L, 40_000L), listOf(timer.waiting(), timer.beat(), timer.beat()))
        loop.cancel()
    }

    @Test
    fun `a kept list that is not a file is said to be unreadable, not missing`() = runBlocking {
        val kept = Files.createDirectories(StatePaths(tmp).modelRosterFile(DOWN_HEAD))

        rosters().resolve(heads)

        assertTrue(daemonLog.any { "$kept could not be read" in it }, "$daemonLog")
    }
}
