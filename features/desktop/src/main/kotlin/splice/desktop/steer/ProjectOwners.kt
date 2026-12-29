package splice.desktop.steer

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val FAILED_ROUTE = "failed"
private const val STATUS_FIELD = "status"
private const val PROJECT_ACTION = "action"

/** One gate per conversation, shared by the Desktop hook, agent mail and the signed phone route. */
public class ProjectOwners(
    paths: StatePaths,
    profiles: SignedSteerPaths,
    door: String,
    seatGroup: String? = null,
) {
    private val runs = paths.stateDir.resolve("project-runs")
    private val seats = ProjectSeat(paths, door, seatGroup)
    private val chats = ProjectChats(profiles)
    internal var inbox: DesktopPeerDirectDelivery? = null
    private val slots = ConcurrentHashMap<String, ProjectSlot>()
    private val io = ProcessDispatchers().io()

    private fun slot(chat: ProjectChat): ProjectSlot =
        slots.computeIfAbsent(chat.cli) { ProjectSlot(runs.resolve("$it.json"), seats) }

    /** A null result leaves delivery with the existing live turn, never a second writer. */
    internal suspend fun hand(
        steer: DesktopSteer,
        offer: ProjectOffer,
    ): SteerSubmission? = withContext(io) {
        val chat = chats.find(offer.target) ?: return@withContext null
        slot(chat).hand(chat, steer, offer)
    }

    /** The caller supplies identities and events, never an executable, directory, model or launch specification. */
    public suspend fun event(steer: DesktopSteer, body: JsonObject): String = withContext(io) {
        val session = JsonScalars.str(body, "session") ?: return@withContext FAILED_ROUTE
        val chat = chats.find(session) ?: return@withContext if (slots.containsKey(session)) FAILED_ROUTE else "other"
        if (chat.cli != session) return@withContext FAILED_ROUTE
        val route = slot(chat).event(chat, steer, body)
        if (JsonScalars.str(body, PROJECT_ACTION) == "state" && JsonScalars.str(body, STATUS_FIELD) == "idle") {
            inbox?.idle(chat.peer)
        }
        route
    }
}

internal data class ProjectOffer(val target: String, val item: DeliveredSteer, val onReceipt: SteerReceiptListener?)

// The peer journal and Seatd hold the text. Only the launch key, outstanding receipts and the
// last written row survive a gateway restart here. A HostLoop with an older tip must keep forwarding.
@Serializable
private data class ProjectRun(
    val launch: String? = null,
    val pending: Map<String, String> = emptyMap(),
    val tip: String? = null,
    val last: String? = null,
)

private class ProjectSlot(private val file: Path, private val seats: ProjectSeat) {
    private val gate = Mutex()
    private val json = SpliceJson.ignoreUnknown
    private var host: String? = null
    private var status: String? = null
    private var run = if (Files.exists(file)) {
        json.decodeFromString(ProjectRun.serializer(), Files.readString(file))
    } else {
        ProjectRun()
    }

    private fun save(next: ProjectRun) {
        SecureFile.writeAtomic0600(file, json.encodeToString(ProjectRun.serializer(), next))
        run = next
    }

    suspend fun hand(chat: ProjectChat, steer: DesktopSteer, offer: ProjectOffer): SteerSubmission? = gate.withLock {
        if (!offer.item.asUser && waiting(chat)) return@withLock SteerSubmission.NotActive(offer.item.id, offer.target)
        if (!canResume(chat)) return@withLock null
        val seat = owner(chat)
        val launch = requireNotNull(run.launch)
        val item = offer.item
        if (!item.asUser) {
            val sent = steer.offer(offer, setOf(launch))
            if (sent is SteerSubmission.Handed) pending(item.id, item.id)
            return@withLock sent
        }
        sendPhone(seat, steer, offer, launch)
    }

    private fun waiting(chat: ProjectChat): Boolean = chat.hasOpenCard || (status == "waiting" && chat.hasHost())

    private fun canResume(chat: ProjectChat): Boolean {
        val enrolledIdle = host != null && status == "idle" && !chat.busy
        val hostMayWrite = run.launch == null && !enrolledIdle
        if (hostMayWrite && chat.hasHost()) return false
        return chat.hasTranscript() && seats.available()
    }

    private suspend fun sendPhone(
        seat: JsonObject,
        steer: DesktopSteer,
        offer: ProjectOffer,
        launch: String,
    ): SteerSubmission {
        val item = offer.item
        val recorded = steer.reserve(offer, setOf(launch))
        if (recorded is SteerSubmission.Handed) {
            val action = seats.actionId(seat, "phone:${item.id}")
            pending(action, item.id)
            try {
                seats.input(seat, action, item.text)
            } catch (failure: IOException) {
                HandledFailures.record("desktop.project.input", failure)
                steer.recordReceipt(item.id, SteerDelivery.UNKNOWN)
            }
        }
        return recorded
    }

    private fun pending(action: String, steerId: String) {
        save(run.copy(pending = run.pending + (action to steerId)))
    }

    private suspend fun owner(chat: ProjectChat): JsonObject {
        val existing = run.launch?.let { seats.inspect(it) }
        if (existing != null) return existing
        val program = chat.program() ?: throw IOException("No installed CLI matches the Project history")
        val key = "project-${UUID.randomUUID()}"
        // Publish before spawn: even the first session.start must address its own private mailbox.
        save(ProjectRun(launch = key, tip = run.tip))
        val seat = seats.launch(chat, program, key)
        seats.initialize(seat)
        return seat
    }

    suspend fun event(chat: ProjectChat, steer: DesktopSteer, body: JsonObject): String = gate.withLock {
        val launch = JsonScalars.str(body, "launch")
        if (launch != null) {
            if (launch == run.launch) workerEvent(steer, body)
            return@withLock "ok"
        }
        val source = JsonScalars.str(body, "host") ?: return@withLock FAILED_ROUTE
        if (JsonScalars.str(body, PROJECT_ACTION) == "stop") return@withLock stop(steer)
        hostEvent(chat, body, source)
    }

    private suspend fun hostEvent(chat: ProjectChat, body: JsonObject, source: String): String {
        when (JsonScalars.str(body, PROJECT_ACTION)) {
            "open" -> {
                host = source
                status = JsonScalars.str(body, STATUS_FIELD)
            }
            "prompt" -> return prompt(chat, body)
            "state" -> if (source == host) status = JsonScalars.str(body, STATUS_FIELD)
            "close" -> if (source == host) host = null
            else -> return FAILED_ROUTE
        }
        return "ok"
    }

    private suspend fun stop(steer: DesktopSteer): String {
        val key = run.launch ?: return "finished"
        val id = run.last ?: return "finished"
        val waiter = steer.takeWaiterOrWait(setOf(key)) ?: return FAILED_ROUTE
        waiter.complete(DeliveredSteer(id, "", asUser = false, stop = true))
        return "sent"
    }

    private suspend fun prompt(chat: ProjectChat, body: JsonObject): String {
        val current = run.tip == null || run.tip == JsonScalars.str(body, "tip")
        if (run.launch == null && current) {
            if (run.tip != null) save(ProjectRun())
            host = JsonScalars.str(body, "host")
            status = "busy"
            return "local"
        }
        val text = JsonScalars.str(body, "text") ?: return FAILED_ROUTE
        val id = JsonScalars.str(body, "id") ?: return FAILED_ROUTE
        if (body["attachments"] == JsonPrimitive(true) || text.isBlank()) return FAILED_ROUTE
        val seat = owner(chat)
        val action = seats.actionId(seat, "typed:${JsonScalars.str(body, "host")}:$id")
        pending(action, "")
        seats.input(seat, action, text)
        return "sent"
    }

    private suspend fun workerEvent(steer: DesktopSteer, body: JsonObject) {
        when (JsonScalars.str(body, PROJECT_ACTION)) {
            "receipt" -> {
                val id = JsonScalars.str(body, "id") ?: return
                val steerId = run.pending[id] ?: return
                val delivery = SteerDelivery.entries.singleOrNull { it.wire == JsonScalars.str(body, STATUS_FIELD) }
                    ?: return
                if (steerId.isNotEmpty()) steer.recordReceipt(steerId, delivery)
                save(run.copy(pending = run.pending - id, last = id))
            }
            "idle" -> retire(steer, body)
        }
    }

    private suspend fun retire(steer: DesktopSteer, body: JsonObject) {
        // A plugin prompt need not have a Seatd input opener. The CLI's own idle event is
        // authoritative only for the last input it acknowledged, never a later queued one.
        if (run.pending.isNotEmpty() || run.last != JsonScalars.str(body, "last")) return
        val key = requireNotNull(run.launch)
        val seat = seats.inspect(key)
        if (seat != null) seats.retire(seat)
        steer.markIdle(key)
        save(ProjectRun(tip = JsonScalars.str(body, "tip")))
    }
}
