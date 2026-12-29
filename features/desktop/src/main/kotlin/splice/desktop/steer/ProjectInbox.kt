package splice.desktop.steer

import splice.core.util.WallClock
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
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
    private val journal = ProjectJournal(directory)
    private val chats = DesktopProjectChatLiveness()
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
        if (result is ProjectReceipt) ready(message.session)
        return result
    }

    private fun enqueue(message: ProjectMessage, rows: MutableList<PendingMessage>): ProjectResult = when {
        message.action == CANCEL -> journal.finish(PendingMessage(message), "cancelled")
        message.action == HURRY || !matches(message) -> ProjectResult.Absent
        else -> PendingMessage(message).also(rows::add).receipt(clock())
    }

    /** Read a receipt even when Desktop has since archived or removed the chat. */
    public fun status(id: String): ProjectResult {
        if (!verifier.isValidId(id)) return ProjectResult.Invalid
        return journal.edit { rows ->
            journal.stamp(id)?.receipt ?: rows.firstOrNull { it.message.id == id }?.receipt(clock())
                ?: ProjectResult.Absent
        }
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
            else -> row.receipt(clock())
        }
    }

    /** Bind the waiter and a fresh receipt capability together, under the same lock as cancellation and restart. */
    internal inline fun take(session: String, claim: () -> Boolean): DeliveredSteer? {
        if (!journal.hasWork()) return null
        return journal.edit { rows ->
            val now = clock()
            val sessionRows = rows.filter { it.message.session == session }
            if (sessionRows.any { it.receipt(now).delivery == "taken" }) return@edit null
            val row = sessionRows.firstOrNull { it.ticket == null } ?: return@edit null
            val message = row.message
            if (message.action != SEND && message.action != HURRY) return@edit null
            if (!verified(message) || !matches(message)) return@edit null
            if (!claim()) return@edit null
            val ticket = "$PROJECT_TICKET${message.id}:${UUID.randomUUID()}"
            rows[rows.indexOf(row)] = row.copy(ticket = ticket, takenAt = now)
            DeliveredSteer(ticket, message.text)
        }
    }

    /** Only the current attempt can be missed. An old or guessed ticket cannot settle its replacement. */
    internal fun record(ticket: String, delivery: SteerDelivery): Boolean {
        val id = ticket.removePrefix(PROJECT_TICKET).substringBefore(':')
        var wake: String? = null
        val found = journal.edit { rows ->
            val index = rows.indexOfFirst { it.ticket == ticket }
            if (index < 0) return@edit journal.stamp(id)?.ticket == ticket
            val row = rows[index]
            when (delivery) {
                SteerDelivery.ENTERED -> journal.finish(rows.removeAt(index), delivery.wire)
                SteerDelivery.MISSED -> if (!row.uncertain) rows[index] = PendingMessage(row.message)
                SteerDelivery.UNKNOWN -> rows[index] = row.copy(uncertain = true)
                SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> return@edit false
            }
            wake = row.message.session
            true
        }
        wake?.let { ready(it) }
        return found
    }

    private fun matches(message: ProjectMessage): Boolean {
        val file = paths.projectFile(message.target) ?: return false
        return chats.matchesProject(file, message.space, message.session)
    }

    private fun valid(message: ProjectMessage): Boolean {
        if (message.action !in setOf(SEND, HURRY, CANCEL)) return false
        if (!localId.matches(message.target) || message.text.isBlank()) return false
        return listOf(message.id, message.session, message.space).all(verifier::isValidId)
    }

    private fun verified(message: ProjectMessage): Boolean =
        verifier.verifyFields(message.fields(), message.signature)
}
