// NEW: Dec 29, 2026 — a runtime a session opened and dropped leaves /api/perf/runtime: sampling it once must not be
// what keeps it in memory, and in every later sample, for the daemon's life.
package splice.usage.observability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.observation.NoPerfObserver
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.observability.runtime.PerfRuntimeSource
import splice.storage.io.PerfWorkBudget
import java.lang.ref.WeakReference

private const val METRIC = "runtime_tools_active"

// System.gc() returns when its collection is over, and a collection clears every weak reference to an object that
// nothing holds. One is enough; the others are spare.
private const val COLLECTIONS = 5

class PerfRuntimeOwnerReleaseTest {
    private val identity = PerfIdentity("boot", "build", "version", "config")
    private val recorder = PerfRecorder(identity, NoPerfObserver, ElapsedClock { 1L }, WallClock { 1L })
    private val owners = PerfRuntimeOwners()

    /** The session's own hold on its runtime, and the only strong one here. No suspending function may take the runtime
     *  as a value: its saved state would go on holding it from the call stack after the session let go. */
    private var held: PerfRuntimeSource? = null

    private class SessionRuntime : PerfRuntimeSource {
        override fun runtime() =
            JsonObject(mapOf("measurements" to JsonObject(mapOf(METRIC to JsonPrimitive(3)))))
    }

    private fun openSession(): WeakReference<PerfRuntimeSource> {
        val runtime = SessionRuntime()
        held = runtime
        owners.add(runtime)
        return WeakReference(runtime)
    }

    private fun isCollected(runtime: WeakReference<PerfRuntimeSource>): Boolean = (1..COLLECTIONS).any {
        System.gc()
        runtime.refersTo(null)
    }

    /** What each owner in the reply reported for [METRIC]; null for an owner that has no such reading. */
    private suspend fun ApplicationTestBuilder.readings(): List<String> =
        Json.parseToJsonElement(client.get("/api/perf/runtime").bodyAsText()).jsonObject
            .getValue("owner_readings").jsonArray
            .mapNotNull { it.jsonObject.getValue("measurements").jsonObject[METRIC]?.toString() }

    @Test
    fun `a runtime its session dropped is collected and leaves the reply`() = testApplication {
        PerfRuntimeSampling(identity, recorder, owners, enabled = true).use { sampling ->
            application {
                routing {
                    get("/api/perf/runtime") {
                        val reply = sampling.runtime()
                        call.respondText(reply.toString())
                        PerfWorkBudget.release(reply)
                    }
                }
            }
            val runtime = openSession()
            sampling.sample()
            assertEquals(listOf("3.0"), readings(), "an open session's runtime is read")

            held = null
            assertTrue(isCollected(runtime), "the sampler still holds a runtime no session has")
            sampling.sample()
            assertEquals(emptyList<String>(), readings(), "and the next sample no longer lists it")
        }
    }
}
