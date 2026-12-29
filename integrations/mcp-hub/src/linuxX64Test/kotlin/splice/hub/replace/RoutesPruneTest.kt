@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.replace

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import platform.posix.getpid
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.unlink
import splice.hub.front.ContractFixtureSupport
import splice.hub.front.HubCallRig
import splice.hub.http.OK
import splice.hub.http.Request
import splice.hub.http.Rpc
import splice.hub.http.UNAVAILABLE
import splice.hub.lifecycle.HubFiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutesPruneTest {
    @Test
    fun keepAliveForgetsTheRoutesOfEndedLaunchesNothingStillNeeds() {
        val dir = memScoped {
            checkNotNull(mkdtemp("/tmp/splice-hub-routes-XXXXXX".cstr.getPointer(this))).toKString()
        }
        try {
            val files = HubFiles(dir)
            assertEquals(CheckpointOutcome.COMMITTED, files.writeState(Rpc.encode(saved())))
            val hub = ContractFixtureSupport().createHub(files)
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

    @Test
    fun aRestartedFrontFinishesARetirementThatWasBlockedOrUnknown() {
        for (phase in listOf(ReplacementPhase.RETIRE_BLOCKED, ReplacementPhase.RETIRE_UNKNOWN)) {
            withDrain(phase) { rig ->
                rig.runUntil("the $phase drain to end") { rig.hub.replacements.status(DRAINING, ENDED) == null }
                assertTrue(rig.asked.any { it.path == REPLACEMENT_RETIRE }, "$phase")
            }
        }
    }

    @Test
    fun aResumedDrainStopsAskingWhetherItsHolderExited() = withDrain(ReplacementPhase.PAUSED) { rig ->
        rig.runUntil("the drain's claim to be confirmed") { rig.asked.any { it.path.endsWith("/pin/confirm") } }
        rig.runFor(SETTLED_MS)
        assertTrue(rig.asked.any { it.path == REPLACEMENT_EXIT })
        rig.hub.replacements.resume(DRAINING, ENDED) {}
        rig.runUntil("the drain to end") { rig.hub.replacements.status(DRAINING, ENDED) == null }

        rig.runFor(SETTLED_MS)
        rig.asked.clear()
        rig.runFor(SETTLED_MS)
        assertEquals(emptyList(), rig.asked.filter { it.path == REPLACEMENT_EXIT })
    }

    @Test
    fun aPauseIsNotPutOnAHolderThatArrivedWhileItsClaimWasAskedFor() {
        val rig = HubCallRig()
        try {
            rig.holder.init = contract()
            rig.daemonAnswers = { request ->
                if (request.path.endsWith("/pin/acquire")) {
                    rig.holder.generation = "g2"
                    rig.route.generation = "g2"
                }
                answered(request)
            }
            var refusal: String? = null
            rig.hub.replacements.pause(rig.route.server, rig.route.launch) { refusal = it }

            rig.runUntil("the claim to be released") { rig.asked.any { it.path.endsWith("/pin/release") } }
            assertNotNull(refusal)
            assertNull(rig.hub.replacements.status(rig.route.server, rig.route.launch))
        } finally {
            rig.close()
        }
    }

    /** Restores a front whose one drain is in [phase], and starts it as a restart does. */
    private fun withDrain(phase: ReplacementPhase, check: (HubCallRig) -> Unit) {
        val rig = HubCallRig()
        try {
            rig.daemonAnswers = ::answered
            assertEquals(CheckpointOutcome.COMMITTED, rig.files.writeState(Rpc.encode(drained(phase))))
            rig.hub.restore()
            rig.hub.reconcile()
            check(rig)
        } finally {
            rig.close()
        }
    }

    /** A daemon that grants every claim and action, whose holders all still run. */
    private fun answered(request: Request): Pair<Int, String> = when {
        request.path.endsWith("/pin/acquire") -> OK to """{"claim":"$CLAIM"}"""
        request.path == REPLACEMENT_EXIT -> UNAVAILABLE to """{"error":"it still runs"}"""
        else -> NO_CONTENT to ""
    }

    private fun drained(phase: ReplacementPhase): JsonObject {
        val target = RouteKey(DRAINING, ENDED).wire()
        val retiring = buildJsonObject {
            put("candidate_socket", "/tmp/candidate.sock")
            put("candidate_tuple", "tuple")
            put("candidate_generation", "g-candidate")
            put("candidate_shared", true)
        }
        val drain = drain(phase) + ("owner_claim" to JsonPrimitive(CLAIM)) +
            (if (phase == ReplacementPhase.PAUSED) emptyMap() else retiring)
        return buildJsonObject {
            put("routes", JsonObject(mapOf(target to named(DRAINING, ENDED))))
            put("drains", JsonObject(mapOf(target to JsonObject(drain))))
        }
    }

    private fun drain(phase: ReplacementPhase): JsonObject =
        JsonObject(named(DRAINING, ENDED) + contract() + ("phase" to JsonPrimitive(phase.wire)))

    private fun contract(): JsonObject = buildJsonObject {
        put(Rpc.PROTOCOL, "2025-11-25")
        put("capabilities", JsonObject(emptyMap()))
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
        return buildJsonObject {
            put("routes", JsonObject(routes))
            put("drains", JsonObject(mapOf(RouteKey(DRAINING, ENDED).wire() to drain(ReplacementPhase.PAUSED))))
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
private const val CLAIM = "claim"

/** Longer than two of the front's retries. */
private const val SETTLED_MS = 700L
