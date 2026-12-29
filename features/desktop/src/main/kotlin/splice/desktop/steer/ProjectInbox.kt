package splice.desktop.steer

import splice.core.util.WallClock
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.sessions.peerhost.owner.ProjectChatStatus
import java.nio.file.Path
import java.util.UUID

// A colon cannot occur in a steer or peer ID. The released mod carries this ticket unchanged.
internal const val PROJECT_TICKET = "project:"
private const val SEND = "send"
private const val HURRY = "hurry"
private const val CANCEL = "cancel"

internal fun interface ProjectReady {
    operator fun invoke(session: String)
}

/** Signed human input for one Desktop-owned Project chat. No peer mail, window automation or session launch. */
public class ProjectInbox internal constructor(
    directory: Path,
    private val paths: SignedSteerPaths,
    private val verifier: SignedSteerVerifier,
    private val clock: WallClock,
    private val ready: ProjectReady,
) {
    public val coordinator: ProjectCoordinator = ProjectCoordinator(directory, paths, clock, this)
    private val journal = ProjectJournal(directory)
    private val chats = DesktopProjectChatLiveness()
    private val decisions = ProjectDecisions(paths)
    private val localId = Regex("local_[a-fA-F0-9-]{36}")

    /** Commit before signalling the live mod. A duplicate reports the same queue entry or its terminal receipt. */
    public fun submit(message: ProjectMessage): ProjectResult {
        if (!valid(message)) return ProjectResult.Invalid
        if (!verified(message)) return ProjectResult.Unsigned
        val result = journal.edit { rows ->
            val stamp = journal.stamp(message.id)
            val row = rows.firstOrNull { it.message.id == message.id }
            when {
                stamp != null -> if (stamp.digest == message.digest()) stamp.receipt else ProjectResult.Conflict
                row != null -> update(message, row, rows)
                else -> enqueue(message, rows)
            }
        }
        if (result is ProjectReceipt) notifySession(message.session)
        return result
    }

    private fun enqueue(message: ProjectMessage, rows: MutableList<PendingMessage>): ProjectResult = when {
        message.action == CANCEL -> journal.finish(PendingMessage(message), "cancelled")
        message.action == HURRY || !matches(message) -> ProjectResult.Absent
        else -> {
            val pending = PendingMessage(message)
            blocked(pending) ?: pending.also(rows::add).receipt(clock())
        }
    }

    /** Read a receipt even when Desktop has since archived or removed the chat. */
    public fun status(id: String): ProjectResult {
        if (!verifier.isValidId(id)) return ProjectResult.Invalid
        return journal.edit { rows ->
            journal.stamp(id)?.receipt?.let { return@edit it }
            val row = rows.firstOrNull { it.message.id == id } ?: return@edit ProjectResult.Absent
            val current = currentReceipt(row)
            if (current.delivery == "not_sent") rows.remove(row)
            current
        }
    }

    private fun currentReceipt(row: PendingMessage): ProjectReceipt {
        val receipt = row.receipt(clock())
        if (row.ticket != null) return receipt
        val message = row.message
        val file = paths.projectFile(message.target)
        val status = file?.let { chats.projectStatus(it, message.space, message.session) } ?: ProjectChatStatus.GONE
        val reason = status.reason ?: if (verified(message)) null else "signing_key_changed"
        if (reason == null) blocked(row)?.let { return it }
        return coordinator.describe(receipt.copy(reason = reason), message.address())
    }

    private fun blocked(row: PendingMessage): ProjectReceipt? {
        val state = cardState(row.message) ?: return null
        if (state == CardState.OPEN) return null
        return journal.finish(row, "not_sent", state)
    }

    private fun cardState(message: ProjectMessage): CardState? = message.card?.let { decisions.inspect(message) }

    private fun available(message: ProjectMessage): Boolean {
        val state = cardState(message)
        return state == null || state == CardState.OPEN
    }

    // A signed cancellation arriving before the original send also leaves a tombstone. Once claimed, cancellation
    // and Send now answer what actually happened; neither can call an in-flight prompt back or launch a second one.
    private fun update(
        message: ProjectMessage,
        row: PendingMessage,
        rows: MutableList<PendingMessage>,
    ): ProjectResult {
        if (row.message.digest() != message.digest()) return ProjectResult.Conflict
        if (row.ticket != null) return row.receipt(clock())
        return when {
            message.action == CANCEL -> {
                rows.remove(row)
                journal.finish(row, "cancelled")
            }
            message.action == HURRY && row.message.action != HURRY -> {
                rows.remove(row)
                val next = row.copy(message = message)
                rows.add(rows.indexOfLast { it.message.action == HURRY } + 1, next)
                next.receipt(clock())
            }
            !verified(row.message) -> {
                val renewed = row.copy(message = message)
                rows[rows.indexOf(row)] = renewed
                renewed.receipt(clock())
            }
            else -> row.receipt(clock())
        }
    }

    /** Bind the waiter and a fresh receipt capability together, under the same lock as cancellation and restart. */
    internal inline fun take(session: String, poll: ProjectPoll, claim: () -> Boolean): DeliveredSteer? {
        if (!journal.hasWork() || coordinator.needsComputer(session)) return null
        return journal.edit { rows ->
            val now = clock()
            val sessionRows = rows.filter { it.message.session == session }
            if (sessionRows.any { it.receipt(now).delivery == "taken" }) return@edit null
            val row = sessionRows.firstOrNull { eligible(it, poll) } ?: return@edit null
            if (row.turn == poll.turn || !claim()) return@edit null
            val message = row.message
            val ticket = "$PROJECT_TICKET${message.id}:${UUID.randomUUID()}"
            rows[rows.indexOf(row)] = row.copy(ticket = ticket, takenAt = now, turn = poll.turn)
            val confirmation = message.card?.let { CardConfirmation(message.target, it) }
            DeliveredSteer(ticket, message.text, confirmation = confirmation)
        }
    }

    private fun eligible(row: PendingMessage, poll: ProjectPoll): Boolean {
        if (row.ticket != null) return false
        val message = row.message
        if (message.action != SEND && message.action != HURRY) return false
        if (!verified(message) || !matches(message, poll)) return false
        return coordinator.admits(message, poll.turn) && available(message)
    }

    /** Only the current attempt can be missed. An old or guessed ticket cannot settle its replacement. */
    internal fun record(ticket: String, delivery: SteerDelivery): Boolean {
        val id = ticket.removePrefix(PROJECT_TICKET).substringBefore(':')
        var wake: String? = null
        val found = journal.edit { rows ->
            val index = rows.indexOfFirst { it.ticket == ticket }
            if (index < 0) return@edit journal.settle(ticket, id, delivery)
            val row = rows[index]
            when (delivery) {
                SteerDelivery.ENTERED -> journal.finish(rows.removeAt(index), delivery.wire, cardState(row.message))
                SteerDelivery.UNKNOWN -> journal.finish(rows.removeAt(index), delivery.wire)
                SteerDelivery.MISSED -> rows[index] = PendingMessage(row.message, turn = row.turn)
                SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> return@edit false
            }
            wake = row.message.session
            true
        }
        wake?.let(::notifySession)
        return found
    }

    internal fun notifySession(session: String) {
        ready(session)
        coordinator.changed()
    }

    internal fun queued(space: String): List<ProjectMessage> {
        if (!journal.hasWork()) return emptyList()
        return journal.edit { rows ->
            rows.filter { it.ticket == null && it.message.space == space }
                .map { it.message }
                .filter(::verified)
                .filter(::available)
        }
    }

    internal fun confirmedBy(ticket: String, event: ProjectHook, poll: ProjectPoll): Boolean = journal.edit { rows ->
        val row = rows.singleOrNull { it.ticket == ticket } ?: return@edit false
        val message = row.message
        if (row.turn != poll.turn || message.session != event.session) return@edit false
        val proof = message.card?.let { CardConfirmation(message.target, it) }
        if (event.confirmation != proof || !matches(message, poll)) return@edit false
        verified(message) && available(message)
    }

    /** Resolve all tool arguments from the signed, still-pending packet, never the process's echo. */
    internal fun openChoice(ticket: String, bell: HelperBell): ProjectCard? = journal.edit { rows ->
        val row = rows.singleOrNull { it.ticket == ticket } ?: return@edit null
        val message = row.message
        if (message.id != bell.id || message.address() != bell.destination) return@edit null
        if (row.turn != bell.recipientTurn || !verified(message)) return@edit null
        message.card?.takeIf { it.choice != null && available(message) }
    }

    internal fun ownsTicket(ticket: String, address: ProjectAddress, id: String?): Boolean = journal.edit { rows ->
        val message = rows.singleOrNull { it.ticket == ticket }?.message
        message != null && message.id == id && message.address() == address
    }

    private fun matches(message: ProjectMessage, poll: ProjectPoll? = null): Boolean {
        val file = paths.projectFile(message.target) ?: return false
        return chats.matchesProject(file, message.space, message.session) && poll?.owns(file, message.session) != false
    }

    private fun valid(message: ProjectMessage): Boolean {
        if (message.action !in setOf(SEND, HURRY, CANCEL)) return false
        if (message.card?.valid() == false) return false
        if (!localId.matches(message.target) || message.text.isBlank()) return false
        return listOf(message.id, message.session, message.space).all(verifier::isValidId)
    }

    private fun verified(message: ProjectMessage): Boolean =
        verifier.verifyFields(message.fields(), message.signature)
}
