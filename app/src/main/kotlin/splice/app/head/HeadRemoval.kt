// Removing a command from Models: the read says what a removal
// would leave and who is on the command now, and the removal drops the head from splice.toml through the one topology
// writer (backup first), unlinks the wrapper no other head shares, empties its account order, and records it as retired
// so its requests, sessions and usage stay findable. Every store stays in place. A command a session is running on is
// refused, naming those sessions and what removing it does to them; asked with anyway=true, it is removed. The daemon
// keeps serving the head until it restarts.
package splice.app.head

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.accounts.order.ACCOUNT_ORDER_FILE
import splice.accounts.order.ACCOUNT_PINS_FILE
import splice.accounts.order.AccountOrderStore
import splice.accounts.order.AccountPinStore
import splice.core.auth.SavedPins
import splice.core.json.SpliceJson
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyWriteResult
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.http.JsonReply
import splice.launch.install.WrapperBinSource
import splice.launch.install.WrapperLinks
import splice.sessions.registry.SessionRecord
import splice.storage.config.StatePaths
import splice.storage.retired.RetiredHead
import splice.storage.retired.RetiredHeads
import splice.topology.TopologyWriterSource

// why: the writer's own file-level refusals are filed under the file's name, and this phrase is its drift refusal.
private const val TOPOLOGY_FILE_KEY = "splice.toml"
private const val CHANGED_ON_DISK = "changed while this write was prepared"

internal class HeadRemoval(
    private val writer: TopologyWriterSource,
    wrapperBin: WrapperBinSource,
    private val statePaths: StatePaths,
    private val facts: HeadRemovalFacts,
    private val log: LogSink,
) {
    private val json = SpliceJson.ignoreUnknown
    private val retired = RetiredHeads(statePaths.stateDir)
    private val links = WrapperLinks(wrapperBin, log)

    /** What stays, and who is on the command now. */
    fun read(key: String): JsonReply {
        val topology = stored()?.topology ?: return refusal(HttpStatusCode.ServiceUnavailable, "topology is not wired")
        if (key !in topology.heads) return refusal(HttpStatusCode.NotFound, "unknown head: $key")
        val requests = facts.requestsOf(key)
        val sessions = facts.sessionsOf(key)
        return JsonReply(
            HttpStatusCode.OK,
            buildJsonObject {
                put("requests", requests.count)
                put("requests_unread", requests.unread)
                put("sessions", sessions.count)
                put("sessions_unread", sessions.unread)
            }.toString(),
        )
    }

    /** The commands removed from splice.toml whose history stays: what Requests and Sessions list beside the live ones. */
    fun retiredList(): JsonReply = JsonReply(
        HttpStatusCode.OK,
        buildJsonObject {
            putJsonArray("retired") {
                retired.all().forEach { head ->
                    addJsonObject {
                        put("key", head.key)
                        put("command", head.command)
                    }
                }
            }
        }.toString(),
    )

    /** [key] dropped, or refused while a session runs on it unless [anyway]. One removal at a time: two of one head
     *  would both record it as retired, and the later one's refused write would take that record back. */
    @Synchronized
    fun remove(key: String, anyway: Boolean): JsonReply {
        val stored = stored()
        val running = facts.runningOn(key)
        return when {
            stored == null -> refusal(HttpStatusCode.ServiceUnavailable, "topology is not readable")
            key !in stored.topology.heads -> refusal(HttpStatusCode.NotFound, "unknown head: $key")
            running.isNotEmpty() && !anyway -> inUse(running)
            else -> drop(key, stored)
        }
    }

    private fun inUse(running: List<SessionRecord>): JsonReply = JsonReply(
        HttpStatusCode.Conflict,
        buildJsonObject {
            put("error", "in use")
            put("live_sessions", facts.sessionList(running))
            put("anyway", "add ?anyway=true to remove it now; these sessions lose it when splice next restarts")
        }.toString(),
    )

    private fun drop(key: String, stored: Stored): JsonReply {
        val topology = stored.topology
        val command = commandOf(key, topology)
        val earlier = retired.all().firstOrNull { it.key == key }
        // The record comes first: a head gone from splice.toml with no record would lose its history's door.
        retired.retire(RetiredHead(key, command, facts.transcriptRoot(key)?.toString()))
        val result = writer()?.write(without(topology, key), stored.tree)
        if (result !is TopologyWriteResult.Written) {
            if (earlier == null) retired.rejoin(key) else retired.retire(earlier)
            return if (result is TopologyWriteResult.Refused) {
                refused(key, result.findings)
            } else {
                refusal(HttpStatusCode.ServiceUnavailable, "topology is not wired")
            }
        }
        unlink(command, topology.heads.filterKeys { it != key }.keys, topology)
        AccountOrderStore(statePaths.stateDir.resolve(ACCOUNT_ORDER_FILE)).set(key, emptyList())
        AccountPinStore(statePaths.stateDir.resolve(ACCOUNT_PINS_FILE)).set(key, SavedPins())
        return JsonReply(HttpStatusCode.OK, "{}")
    }

    /** The writer's refusal, said and logged: a file that changed since splice read it, or a finding the remaining
     *  config trips, each logged with its key path so the cause is in the daemon log at every refusal. */
    private fun refused(key: String, findings: List<TopologyFinding>): JsonReply {
        findings.forEach { log("[models] removing $key refused: ${it.text()}") }
        val changed = findings.any { it.path == TOPOLOGY_FILE_KEY && it.message.contains(CHANGED_ON_DISK) }
        return JsonReply(
            HttpStatusCode.UnprocessableEntity,
            buildJsonObject {
                put("error", "not removed")
                put("reason", if (changed) "changed" else "config")
                putJsonArray("findings") { findings.forEach { add(JsonPrimitive(it.text())) } }
            }.toString(),
        )
    }

    /** splice.toml as read: its tree, which a removal is written over or refused, and that tree decoded. */
    private data class Stored(val tree: JsonObject, val topology: Topology)

    private fun stored(): Stored? {
        val current = writer() ?: return null
        return Cancellables.runCatchingCancellable {
            current.current().let { tree -> Stored(tree, json.decodeFromJsonElement(Topology.serializer(), tree)) }
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record("head_removal.read_topology", failure, log)
                null
            },
        )
    }

    private fun without(topology: Topology, key: String): Topology = topology.copy(
        heads = topology.heads - key,
        projects = topology.projects.mapValues { (_, project) -> project.copy(heads = project.heads - key) },
    )

    private fun commandOf(key: String, topology: Topology): String = topology.heads[key]?.claude?.command ?: key

    /** The wrapper link goes unless another head still answers to the same command; a link that will not go stays. */
    private fun unlink(command: String, others: Set<String>, topology: Topology) {
        if (others.any { commandOf(it, topology) == command }) return
        links.unlink(command)
    }

    private fun refusal(status: HttpStatusCode, message: String): JsonReply =
        JsonReply(status, buildJsonObject { put("error", message) }.toString())
}
