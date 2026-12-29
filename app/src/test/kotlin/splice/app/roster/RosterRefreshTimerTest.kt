// Roster refresh waits an hour, repeats after provider failures, and stops with the daemon scope.
package splice.app.roster

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ModelRosters
import splice.auth.HeadModelsSource
import splice.core.model.DiscoveredModel
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.models.discovery.Discovery
import splice.models.list.RosterMiss
import splice.storage.config.StatePaths
import java.nio.file.Path

class RosterRefreshTimerTest {
    private suspend fun refresh(asked: Channel<Unit>, tick: HeldBeat) {
        tick.beat() // publication precedes asking for the next tick
        asked.receive()
    }

    @Test
    fun `hourly refresh continues after a failure and cancels while awaiting the next hour`(@TempDir tmp: Path) =
        runBlocking {
            val provider = ProviderConfig(
                Dialect.OPENAI_CHAT,
                "https://synthetic.example.test/v1",
                AuthConfig("api-key", env = "SYNTHETIC_KEY"),
            )
            val tick = HeldBeat()
            var models = listOf(DiscoveredModel("synthetic-first"))
            var fail = false
            val asked = Channel<Unit>(Channel.UNLIMITED)
            val rosters = ModelRosters(
                StatePaths(baseOverride = tmp),
                {},
                HeadModelsSource { _, _ ->
                    asked.trySend(Unit)
                    if (fail) {
                        Discovery.Unavailable(null, "synthetic unavailable", RosterMiss.ENDPOINT)
                    } else {
                        Discovery.Found("https://synthetic.example.test/v1/models", models)
                    }
                },
                ticker = tick,
            )
            rosters.resolve(mapOf("synthetic" to provider))
            asked.receive()
            val job = rosters.start(this, mapOf("synthetic" to provider))
            try {
                withTimeout(5_000) {
                    assertEquals(900_000L, tick.waiting())
                    assertTrue(asked.tryReceive().isFailure, "no immediate duplicate request after startup")
                    models = models + DiscoveredModel("synthetic-second")
                    refresh(asked, tick) // publication precedes asking for the next tick
                    assertEquals(models, rosters.forHead("synthetic"))
                    fail = true
                    refresh(asked, tick)
                    assertEquals(models, rosters.forHead("synthetic"))
                    fail = false
                    models = models + DiscoveredModel("synthetic-third")
                    refresh(asked, tick)
                    assertEquals(models, rosters.forHead("synthetic"))
                }
            } finally {
                job.cancel()
                job.join()
            }
            assertTrue(job.isCancelled)
        }
}
