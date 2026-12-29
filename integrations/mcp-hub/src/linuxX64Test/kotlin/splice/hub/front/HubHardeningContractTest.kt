@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.front

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.getenv
import platform.posix.listen
import platform.posix.mkdir
import platform.posix.mkdtemp
import platform.posix.pipe
import platform.posix.rmdir
import platform.posix.socket
import platform.posix.unlink
import splice.hub.handshake.CAPABILITIES
import splice.hub.handshake.Holder
import splice.hub.http.HolderLink
import splice.hub.http.JsonText
import splice.hub.http.Rpc
import splice.hub.io.Bytes
import splice.hub.io.Clock
import splice.hub.io.Fd
import splice.hub.io.Ids
import splice.hub.io.Loop
import splice.hub.io.Sys
import splice.hub.io.UnixSocket
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.HolderDrainControl
import splice.hub.lifecycle.HubFileReadResult
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.HubSafeFileReader
import splice.hub.lifecycle.Links
import splice.hub.lifecycle.Timers
import splice.hub.replace.ATTEST
import splice.hub.replace.CheckpointOutcome
import splice.hub.replace.HolderReplacements
import splice.hub.replace.REPLACEMENT_COMMIT
import splice.hub.replace.REPLACEMENT_EXIT
import splice.hub.replace.REPLACEMENT_RETIRE
import splice.hub.replace.REPLACEMENT_ROLLBACK
import splice.hub.replace.REPLACEMENT_START
import splice.hub.replace.ROUTE_KEY_DELIMITER
import splice.hub.replace.ReplacementCandidate
import splice.hub.replace.ReplacementCheckpointProposal
import splice.hub.replace.ReplacementPhase
import splice.hub.replace.ReplacementPhaseCodec
import splice.hub.replace.Route
import splice.hub.replace.RouteKey
import splice.hub.replace.RouteKeyCodec
import splice.hub.replace.RoutePatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HubHardeningContractTest {
    private val support = ContractFixtureSupport()

    @Test
    fun ioPrimitivesReuseReadBufferAndPackUnixSockets() {
        val sys = Sys()
        verifyReusedPipeReads(sys)
        verifyUnixSocketBindAndConnect(sys)
    }

    @Test
    fun replacementPhasesRouteKeysAndBooleanDecodingAreTyped() {
        val codec = ReplacementPhaseCodec()
        for (phase in ReplacementPhase.entries) {
            assertEquals(phase, codec.parse(phase.wire))
        }
        assertEquals(ReplacementPhase.PAUSED, codec.parse(null))
        assertFailsWith<IllegalArgumentException> { codec.parse("bogus_phase") }

        val keyCodec = RouteKeyCodec()
        val withLaunch = RouteKey(SERVER_ALPHA, LAUNCH_1)
        assertEquals(withLaunch, keyCodec.parse(withLaunch.wire()))
        val emptyLaunch = RouteKey(SERVER_BETA, "")
        assertEquals(emptyLaunch, keyCodec.parse(emptyLaunch.wire()))
        assertNull(keyCodec.parse("no-delimiter"))

        val bools = buildJsonObject {
            put("real_true", true)
            put("real_false", false)
            put("str_true", "true")
            put("str_false", "false")
        }
        assertEquals(true, Rpc.bool(bools, "real_true"))
        assertEquals(false, Rpc.bool(bools, "real_false"))
        assertNull(Rpc.bool(bools, "str_true"), "string booleans must not decode as JSON booleans")
        assertNull(Rpc.bool(bools, "str_false"), "string booleans must not decode as JSON booleans")
        assertNull(Rpc.bool(bools, "missing"))
    }

    @Test
    fun atomicCheckpointHandlesPauseAndFenceOutcomes() {
        val harness = ReplacementHarness(support)
        try {
            harness.nextOutcome = CheckpointOutcome.NOT_COMMITTED
            assertNotNull(harness.replacements.candidates.pause(harness.route, harness.oldHolder, CLAIM_1))
            assertNull(harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1))
            assertEquals(1, harness.proposals.size)
            assertEquals(0, harness.changedCount)

            harness.nextOutcome = CheckpointOutcome.UNKNOWN
            val unknownPause = harness.replacements.candidates.pause(harness.route, harness.oldHolder, CLAIM_1)
            assertTrue(unknownPause?.contains("unknown") == true)
            assertNull(harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1))

            harness.nextOutcome = CheckpointOutcome.COMMITTED
            assertNull(harness.replacements.candidates.pause(harness.route, harness.oldHolder, CLAIM_1))
            val paused = assertNotNull(harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1))
            assertEquals(ReplacementPhase.PAUSED, paused.phase)
            assertEquals(CLAIM_1, paused.ownerClaim)
            assertTrue(harness.replacements.admissions.paused(harness.route))
            val unresolved = Route(SERVER_BETA, "")
            assertFalse(harness.replacements.admissions.paused(unresolved), "a route with no holder is not this one's")

            harness.nextOutcome = CheckpointOutcome.NOT_COMMITTED
            assertEquals(CheckpointOutcome.NOT_COMMITTED, harness.replacements.fence(paused))
            assertNull(harness.oldHolder.retirementFence)
            assertTrue(harness.oldLink.accepts("{}"), "NOT_COMMITTED fence must unseal link")

            harness.nextOutcome = CheckpointOutcome.UNKNOWN
            assertEquals(CheckpointOutcome.UNKNOWN, harness.replacements.fence(paused))
            assertNull(harness.oldHolder.retirementFence)
            assertFalse(harness.oldLink.accepts("{}"), "UNKNOWN fence must keep link sealed")

            harness.oldLink.unseal()
            harness.nextOutcome = CheckpointOutcome.COMMITTED
            assertEquals(CheckpointOutcome.COMMITTED, harness.replacements.fence(paused))
            assertEquals(GEN_OLD, harness.oldHolder.retirementFence)
            assertFalse(harness.oldLink.accepts("{}"))
        } finally {
            harness.close()
        }
    }

    @Test
    fun atomicCheckpointCommitsRoutePatchesOnlyOnCommitted() {
        val harness = ReplacementHarness(support)
        val candidate = ReplacementCandidate(NEW_SOCK, "tuple-new", GEN_NEW, true)
        val newLink = support.makeHolderLink(NEW_SOCK)
        val newHolder = Holder(NEW_SOCK).apply {
            generation = GEN_NEW
            attestedGeneration = GEN_NEW
            ready = true
            link = newLink
            init = harness.oldHolder.init
        }
        harness.known[newHolder.socket] = newHolder
        try {
            assertNull(harness.replacements.candidates.pause(harness.route, harness.oldHolder, CLAIM_1))
            assertNull(harness.replacements.candidates.startCandidate(harness.route, candidate) {})
            assertEquals(
                ReplacementPhase.CANDIDATE_READY,
                harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1)?.phase,
            )
            assertEquals(candidate, harness.replacements.candidates.claimCandidate(harness.route))

            val patchMap = mapOf(harness.route.key() to RoutePatch(candidate.socket, candidate.generation, null))
            harness.nextOutcome = CheckpointOutcome.NOT_COMMITTED
            assertEquals(
                CheckpointOutcome.NOT_COMMITTED,
                harness.replacements.candidates.routed(harness.route, candidate, patchMap),
            )
            assertEquals(
                ReplacementPhase.COMMITTING,
                harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1)?.phase,
            )
            assertTrue(harness.appliedRoutes.isEmpty())

            harness.nextOutcome = CheckpointOutcome.COMMITTED
            assertEquals(
                CheckpointOutcome.COMMITTED,
                harness.replacements.candidates.routed(harness.route, candidate, patchMap),
            )
            assertEquals(
                ReplacementPhase.ROUTED,
                harness.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1)?.phase,
            )
            assertEquals(listOf(patchMap), harness.appliedRoutes)
        } finally {
            newLink.close()
            harness.close()
        }
    }

    @Test
    fun nativeMatchesSharedContractConstantsAndRoutes() {
        val contract = support.loadContract()
        val fieldsObj = contract.getValue("front_state_fields").jsonObject
        val daemonRoutesObj = contract.getValue("daemon_routes").jsonObject
        val phasesObj = contract.getValue("replacement_phases").jsonObject

        val fixturePhases = phasesObj.getValue("all").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(fixturePhases, ReplacementPhase.entries.map { it.wire })
        assertEquals(phasesObj.getValue("unpinning").jsonPrimitive.content, ReplacementPhase.UNPINNING.wire)

        val fixtureVersions = contract.getValue("protocol_versions").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(fixtureVersions, Rpc.VERSIONS)
        assertEquals(PROTOCOL_2025, Rpc.VERSIONS.first())

        assertEquals(
            fieldsObj.getValue("route_key_delimiter").jsonPrimitive.content,
            ROUTE_KEY_DELIMITER.toString(),
        )
        assertEquals(daemonRoutesObj.getValue("attest").jsonPrimitive.content, ATTEST)
        assertEquals(daemonRoutesObj.getValue("replacement_start").jsonPrimitive.content, REPLACEMENT_START)
        assertEquals(daemonRoutesObj.getValue("replacement_commit").jsonPrimitive.content, REPLACEMENT_COMMIT)
        assertEquals(daemonRoutesObj.getValue("replacement_retire").jsonPrimitive.content, REPLACEMENT_RETIRE)
        assertEquals(daemonRoutesObj.getValue("replacement_rollback").jsonPrimitive.content, REPLACEMENT_ROLLBACK)
        assertEquals(daemonRoutesObj.getValue("replacement_exit").jsonPrimitive.content, REPLACEMENT_EXIT)
    }

    @Test
    fun nativeRoundTripsSharedSampleFrontState() {
        val contract = support.loadContract()
        val filesObj = contract.getValue("files").jsonObject
        val fieldsObj = contract.getValue("front_state_fields").jsonObject
        val drainRoutesObj = contract.getValue("drain_routes").jsonObject

        val dir = support.tempDir()
        val hubDir = "$dir/${filesObj.getValue("hub_dir").jsonPrimitive.content}"
        mkdir(hubDir, MODE_DIR_PRIVATE)
        val frontPath = "$hubDir/${filesObj.getValue("front_state").jsonPrimitive.content}"
        try {
            val hubFiles = HubFiles(hubDir)
            assertEquals("$dir/${filesObj.getValue("tool_results_dir").jsonPrimitive.content}", hubFiles.toolResultsDir)
            val hub = support.createHub(hubFiles)
            val control = HolderDrainControl(hub)
            assertTrue(control.handles(drainRoutesObj.getValue("pause").jsonPrimitive.content))
            assertTrue(control.handles(drainRoutesObj.getValue("status").jsonPrimitive.content))
            assertTrue(control.handles(drainRoutesObj.getValue("replace").jsonPrimitive.content))

            val sampleState = contract.getValue("sample_front_state").jsonObject
            assertEquals(CheckpointOutcome.COMMITTED, hubFiles.writeState(Rpc.encode(sampleState)))
            hub.restore()
            assertRestoredSampleState(hub)

            assertTrue(hub.save())
            val resaved = assertNotNull(hubFiles.loadState())
            assertResavedSampleState(resaved, fieldsObj)
            assertResavedExchanges(sampleState.getValue(RELAY).jsonObject, resaved.getValue(RELAY).jsonObject)
            unlink(frontPath)
        } finally {
            rmdir(hubDir)
            rmdir(dir)
        }
    }

    @Test
    fun aRetainedExchangeThatNamesNoGenerationStopsTheRestoreAndStaysOnDisk() {
        val dir = support.tempDir()
        val hubFiles = HubFiles(dir)
        try {
            val sample = support.loadContract().getValue("sample_front_state").jsonObject
            for (ledger in listOf("calls", "server_requests")) {
                val broken = withoutGeneration(sample, ledger)
                assertEquals(CheckpointOutcome.COMMITTED, hubFiles.writeState(Rpc.encode(broken)))
                assertFailsWith<IllegalArgumentException>(ledger) { support.createHub(hubFiles).restore() }
                assertEquals(broken, hubFiles.loadState())
            }
        } finally {
            unlink("$dir/front.json")
            rmdir(dir)
        }
    }

    @Test
    fun aCandidateOnAnEarlierHoldersSocketStartsWithNothingOfThatHolder() {
        val harness = ReplacementHarness(support)
        val earlier = Holder(NEW_SOCK).apply {
            generation = GEN_OLD
            listed = true
            reverseResponseRetries = 1
        }
        harness.known[NEW_SOCK] = earlier
        try {
            val candidate = ReplacementCandidate(NEW_SOCK, "tuple-new", GEN_NEW, true)
            assertNull(harness.replacements.candidates.pause(harness.route, harness.oldHolder, CLAIM_1))
            assertNull(harness.replacements.candidates.startCandidate(harness.route, candidate) {})

            assertEquals(GEN_NEW, earlier.generation)
            assertFalse(earlier.listed, "the new server's tool list was never handed to the daemon")
            assertEquals(0, earlier.reverseResponseRetries, "the new holder has tried no reply yet")
        } finally {
            harness.close()
        }
    }

    private fun withoutGeneration(state: JsonObject, ledger: String): JsonObject {
        val relay = state.getValue(RELAY).jsonObject
        val exchanges = relay.getValue(ledger).jsonObject.mapValues { JsonObject(it.value.jsonObject - "generation") }
        return JsonObject(state + (RELAY to JsonObject(relay + (ledger to JsonObject(exchanges)))))
    }

    /** Each exchange still names who asked, under which id, and the exact holder generation that owes the answer. */
    private fun assertResavedExchanges(sample: JsonObject, resaved: JsonObject) {
        for ((ledger, id) in listOf("calls" to "client_id", "server_requests" to "response_id")) {
            val kept = resaved.getValue(ledger).jsonObject
            val expected = sample.getValue(ledger).jsonObject
            assertEquals(expected.keys, kept.keys)
            expected.forEach { (key, exchange) ->
                for (field in listOf("socket", "generation", "session", id)) {
                    assertEquals(exchange.jsonObject[field], kept.getValue(key).jsonObject[field], "$key $field")
                }
            }
        }
    }

    private fun verifyReusedPipeReads(sys: Sys) = memScoped {
        val ends = allocArray<IntVar>(2)
        assertEquals(0, pipe(ends))
        val readFd = sys.nonblocking(ends[0])
        val writeFd = Fd(ends[1]).cloexec().nonblocking()
        try {
            val first = Bytes().also { it.append("first-chunk") }
            assertEquals(first.size, writeFd.writeFrom(first))
            val into = Bytes()
            assertEquals("first-chunk".length, sys.readInto(readFd, into))
            assertEquals(-1, sys.readInto(readFd, into), "EAGAIN must return -1")

            val second = Bytes().also { it.append("second-chunk") }
            assertEquals(second.size, writeFd.writeFrom(second))
            assertEquals("second-chunk".length, sys.readInto(readFd, into))
            assertEquals("first-chunksecond-chunk", into.text(0, into.size))
        } finally {
            close(readFd)
            close(writeFd.fd)
        }
    }

    private fun verifyUnixSocketBindAndConnect(sys: Sys) {
        val dir = support.tempDir()
        val sockPath = "$dir/test.sock"
        val listener = socket(AF_UNIX, SOCK_STREAM, 0)
        assertTrue(listener >= 0)
        try {
            assertTrue(UnixSocket().bind(listener, sockPath))
            assertEquals(0, listen(listener, 2))
            assertNotNull(Ids.socket(sockPath))
            val client = sys.connectUnix(sockPath)
            assertTrue(client >= 0)
            close(client)

            val waiting = generateSequence { sys.connectUnix(sockPath).takeIf { it >= 0 } }.take(BUSY).toList()
            waiting.forEach { close(it) }
            assertTrue(waiting.size < BUSY, "a listener that takes no more connections must refuse, not block")
        } finally {
            close(listener)
            unlink(sockPath)
            rmdir(dir)
        }
    }

    private fun assertRestoredSampleState(hub: Hub) {
        assertEquals(2, hub.sessions.size)
        assertTrue(assertNotNull(hub.routes.byKey(RouteKey(SERVER_ALPHA, LAUNCH_1))).shared)
        assertFalse(assertNotNull(hub.routes.byKey(RouteKey(SERVER_BETA, ""))).shared)
        assertEquals(
            ReplacementPhase.CANDIDATE_READY,
            hub.holders.replacements.candidates.drain(SERVER_ALPHA, LAUNCH_1)?.phase,
        )
        assertEquals(
            ReplacementPhase.UNPINNING,
            hub.holders.replacements.candidates.drain(SERVER_BETA, "")?.phase,
        )
    }

    private fun assertResavedSampleState(resaved: JsonObject, fieldsObj: JsonObject) {
        val expectedTop = fieldsObj.getValue("top_level").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(expectedTop, resaved.keys)
        val alphaDrain = resaved.getValue("drains").jsonObject.getValue(ALPHA_WIRE_KEY).jsonObject
        assertEquals("candidate_ready", (alphaDrain["phase"] as? JsonPrimitive)?.contentOrNull)
        assertEquals(true, Rpc.bool(alphaDrain, "candidate_shared"))
        assertEquals(
            listOf(ALPHA_WIRE_KEY),
            (alphaDrain["moved"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
        )
    }
}

internal class ContractFixtureSupport {
    fun createHub(hubFiles: HubFiles): Hub {
        val clock = Clock()
        val sys = Sys()
        val loop = Loop(clock)
        val timers = Timers(clock)
        val daemon = Daemon(sys, loop, clock, 0, hubFiles)
        return Hub(hubFiles, daemon, Links(sys, loop), timers, clock)
    }

    fun loadContract(): JsonObject {
        val path = getenv("SPLICE_MCP_HUB_CONTRACT")?.toKString() ?: "contract/mcp-hub-contract.json"
        val result = HubSafeFileReader().read(path)
        val content = checkNotNull(result as? HubFileReadResult.Content) {
            "could not read shared contract fixture at $path: $result"
        }
        return checkNotNull(JsonText.objectOrNull(content.text)) {
            "shared contract fixture at $path is not valid JSON"
        }
    }

    fun tempDir(): String = memScoped {
        val pattern = "/tmp/splice-hub-contract-XXXXXX".cstr.getPointer(this)
        checkNotNull(mkdtemp(pattern)).toKString()
    }

    fun makeHolderLink(socket: String): HolderLink = memScoped {
        val ends = allocArray<IntVar>(2)
        check(pipe(ends) == 0)
        close(ends[0])
        HolderLink(ends[1], socket, Sys(), {}, {})
    }
}

private class ReplacementHarness(support: ContractFixtureSupport) {
    val known = HashMap<String, Holder>()
    val appliedRoutes = ArrayList<Map<RouteKey, RoutePatch>>()
    val proposals = ArrayList<ReplacementCheckpointProposal>()
    var nextOutcome = CheckpointOutcome.COMMITTED
    var changedCount = 0

    val replacements = HolderReplacements(
        known = known,
        applyRoutes = { appliedRoutes += it },
        changed = { changedCount++ },
        persist = { proposal ->
            proposals += proposal
            nextOutcome
        },
    )
    val route = Route(SERVER_ALPHA, LAUNCH_1).apply {
        socket = OLD_SOCK
        generation = GEN_OLD
        shared = true
    }
    val oldLink = support.makeHolderLink(OLD_SOCK)
    val oldHolder = Holder(OLD_SOCK).apply {
        generation = GEN_OLD
        attestedGeneration = GEN_OLD
        ready = true
        link = oldLink
        init = buildJsonObject {
            put(Rpc.PROTOCOL, PROTOCOL_2025)
            put(CAPABILITIES, JsonObject(emptyMap()))
        }
    }

    init {
        known[oldHolder.socket] = oldHolder
    }

    fun close() {
        oldLink.close()
    }
}

private const val MODE_DIR_PRIVATE = 0x1C0u // 0700
private const val RELAY = "relay"
private const val SERVER_ALPHA = "alpha"
private const val SERVER_BETA = "beta"
private const val LAUNCH_1 = "launch-1"
private const val ALPHA_WIRE_KEY = "alpha\nlaunch-1"
private const val OLD_SOCK = "/tmp/old.sock"
private const val NEW_SOCK = "/tmp/new.sock"
private const val GEN_OLD = "gen-old"
private const val GEN_NEW = "gen-new"
private const val CLAIM_1 = "claim-1"
private const val PROTOCOL_2025 = "2025-11-25"

/** More connections than a listener with a backlog of two keeps waiting. */
private const val BUSY = 8
