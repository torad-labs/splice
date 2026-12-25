@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.replace

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import platform.posix.getpid
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.unlink
import splice.hub.front.Hub
import splice.hub.http.Rpc
import splice.hub.io.Clock
import splice.hub.io.Loop
import splice.hub.io.Sys
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.Links
import splice.hub.lifecycle.Timers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RoutesPruneTest {
    @Test
    fun keepAliveForgetsTheRoutesOfEndedLaunchesNothingStillNeeds() {
        val dir = memScoped {
            checkNotNull(mkdtemp("/tmp/splice-hub-routes-XXXXXX".cstr.getPointer(this))).toKString()
        }
        try {
            val files = HubFiles(dir)
            assertEquals(CheckpointOutcome.COMMITTED, files.writeState(Rpc.encode(saved())))
            val hub = hub(files)
            hub.restore()
            // Two initializes still wait: one for the daemon to say where its server runs, one for its server to start.
            hub.routes.resolve(hub.routes.of("resolving", ENDED)) {}
            hub.holders.links.knownInit(hub.routes.of("starting", ENDED)) { _, _ -> }
            hub.keepAlive()

            val kept = assertNotNull(files.loadState()).getValue("routes").jsonObject.keys
            val expected = setOf(
                RouteKey("running", getpid().toString()),
                RouteKey("unlaunched", ""),
                RouteKey(DRAINING, ENDED),
                RouteKey("calling", ENDED),
                RouteKey("resolving", ENDED),
                RouteKey("starting", ENDED),
            )
            assertEquals(expected.map(RouteKey::wire).toSet(), kept)
        } finally {
            unlink("$dir/front.json")
            rmdir(dir)
        }
    }

    private fun hub(files: HubFiles): Hub {
        val clock = Clock()
        val sys = Sys()
        val loop = Loop(clock)
        return Hub(files, Daemon(sys, loop, clock, 0, files), Links(sys, loop), Timers(clock), clock)
    }

    /** Two routes a launch still holds, one of an ended launch, and three more of it that a drain, a call and a
     *  starting server need. */
    private fun saved(): JsonObject {
        val routes = listOf(
            RouteKey("running", getpid().toString()),
            RouteKey("unlaunched", ""),
            RouteKey("ended", ENDED),
            RouteKey(DRAINING, ENDED),
            RouteKey("calling", ENDED),
            RouteKey("starting", ENDED),
        ).associate { it.wire() to named(it.server, it.launch) }
        val drain = JsonObject(
            named(DRAINING, ENDED) + buildJsonObject {
                put(Rpc.PROTOCOL, "2025-11-25")
                put("capabilities", JsonObject(emptyMap()))
                put("phase", ReplacementPhase.PAUSED.wire)
            },
        )
        return buildJsonObject {
            put("routes", JsonObject(routes))
            put("drains", JsonObject(mapOf(RouteKey(DRAINING, ENDED).wire() to drain)))
            put("sessions", JsonObject(emptyMap()))
            put("relay", buildJsonObject { put("calls", JsonObject(mapOf("f:1" to named("calling", ENDED)))) })
        }
    }

    private fun named(server: String, launch: String): JsonObject = buildJsonObject {
        put(SERVER, server)
        put(LAUNCH, launch)
        put(SOCKET, "/tmp/$server.sock")
        put(GENERATION, "g")
    }
}

/** No process has this id: Linux gives out none above 4194304. */
private const val ENDED = "99999999"
private const val DRAINING = "draining"
