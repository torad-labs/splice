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
    private val claims: SteerJournal,
    gatewayOwns: GatewayTurnOwner,
) {
    public val coordinator: ProjectCoordinator = ProjectCoordinator(directory, paths, clock, this)
    internal val controls = ProjectControls(directory, paths, verifier, clock, gatewayOwns)
    private val journal = requireNotNull(claims.projects)
    private val chats = DesktopProjectChatLiveness()
    private val decisions = ProjectDecisions(paths)
    private val checks = ProjectMessageChecks(paths, verifier, chats)

    /** Commit before signalling the live mod. A duplicate reports the same queue entry or its terminal receipt. */
    public fun submit(message: ProjectMessage): ProjectResult {
        if (!checks.valid(message)) return ProjectResult.Invalid
        if (!checks.verified(message)) return ProjectResult.Unsigned
        val matched = message.action != SEND || checks.matches(message)
        val state = initialState(message, matched)
        val stale = staleSignature(message)
        val result = admit(message, matched, state, stale)
        if (result is ProjectReceipt) notifySession(message.session)
        return result
    }

    private fun admit(
        message: ProjectMessage,
        matched: Boolean,
        state: CardState?,
        stale: PendingMessage?,
    ): ProjectResult = journal.edit { rows ->
        val stamp = journal.stamp(message.id)
        val row = rows.firstOrNull { it.message.id == message.id }
        when {
            stamp != null -> if (stamp.digest == message.digest()) stamp.receipt else ProjectResult.Conflict
            row != null && message.action == CANCEL -> update(message, row, rows, stale)
            claims.containsLocked(message.id) -> ProjectResult.Conflict
            row != null -> update(message, row, rows, stale)
            !matched -> ProjectResult.Absent
            else -> enqueue(message, rows, state)
        }
    }

    private fun initialState(message: ProjectMessage, matched: Boolean): CardState? {
        if (message.card == null || message.action != SEND) return null
        if (!matched || journal.stamp(message.id) != null) return CardState.UNAVAILABLE
        return decisions.inspect(message)
    }

    private fun staleSignature(message: ProjectMessage): PendingMessage? {
        if (!journal.hasWork() || message.action == CANCEL) return null
        val prior = journal.edit { rows -> rows.firstOrNull { it.message.id == message.id } } ?: return null
        if (prior.ticket != null || prior.message == message) return null
        return prior.takeUnless { checks.verified(it.message) }
    }

    private fun enqueue(
        message: ProjectMessage,
        rows: MutableList<PendingMessage>,
        state: CardState?,
    ): ProjectResult = when {
        message.action == CANCEL -> journal.finish(PendingMessage(message), "cancelled")
        message.action == HURRY -> ProjectResult.Absent
        else -> {
            val pending = PendingMessage(message)
            blocked(pending, state) ?: pending.also(rows::add).receipt(clock())
        }
    }

    /** Read a receipt even when Desktop has since archived or removed the chat. */
    public fun status(id: String): ProjectResult {
        if (!verifier.isValidId(id)) return ProjectResult.Invalid
        val pending = journal.edit { rows ->
            journal.stamp(id)?.receipt?.let { return it }
            val row = rows.firstOrNull { it.message.id == id } ?: return ProjectResult.Absent
            if (row.ticket == null && claims.containsLocked(id)) {
                return ProjectReceipt(id, row.message.target, "unknown", reason = "steering_claim")
            }
            row
        }
        return if (pending.ticket != null) pending.receipt(clock()) else queuedStatus(pending)
    }

    private fun queuedStatus(pending: PendingMessage): ProjectReceipt {
        val id = pending.message.id
        val state = decisions.inspect(pending.message)
        val described = describe(pending, state)
        return journal.edit { rows ->
            journal.stamp(id)?.receipt?.let { return@edit it }
            val row = rows.first { it.message.id == id }
            if (row != pending) return@edit row.receipt(clock())
            if (described.reason == null) {
                blocked(row, state)?.let {
                    rows.remove(row)
                    return@edit it
                }
            }
            described
        }
    }

    private fun describe(row: PendingMessage, state: CardState?): ProjectReceipt {
        val receipt = row.receipt(clock())
        val message = row.message
        val file = paths.projectFile(message.target)
        val status = file?.let { chats.projectStatus(it, message.space, message.session) } ?: ProjectChatStatus.GONE
        val reason = status.reason ?: if (checks.verified(message)) null else "signing_key_changed"
        if (reason == null && !allowed(message, state)) return receipt
        return coordinator.describe(receipt.copy(reason = reason), message.address())
    }

    private fun blocked(row: PendingMessage, state: CardState?): ProjectReceipt? {
        if (state == null || allowed(row.message, state)) return null
        return journal.finish(row, "not_sent", state)
    }

    private fun allowed(message: ProjectMessage, state: CardState?): Boolean =
        state == null || state == CardState.OPEN || message.card?.kind == "own"

    private fun available(message: ProjectMessage): Boolean = allowed(message, decisions.latest(message))

    // A signed cancellation arriving before the original send also leaves a tombstone. Once claimed, cancellation
    // and Send now answer what actually happened; neither can call an in-flight prompt back or launch a second one.
    private fun update(
        message: ProjectMessage,
        row: PendingMessage,
        rows: MutableList<PendingMessage>,
        stale: PendingMessage?,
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
            row == stale -> {
                val renewed = row.copy(message = message)
                rows[rows.indexOf(row)] = renewed
                renewed.receipt(clock())
            }
            else -> row.receipt(clock())
        }
    }

    /** Bind the waiter and a fresh receipt capability together, under the same lock as cancellation and restart. */
    internal inline fun take(session: String, poll: ProjectPoll, claim: () -> Boolean): DeliveredSteer? {
        val stop = controls.interrupt(session, poll)
        if (stop != null) {
            return if (claim()) DeliveredSteer(stop.id, "", asUser = false, stopTurn = stop.turn) else null
        }
        return takeMessage(session, poll, claim)
    }

    private inline fun takeMessage(session: String, poll: ProjectPoll, claim: () -> Boolean): DeliveredSteer? {
        if (!journal.hasWork() || coordinator.needsComputer(session)) return null
        val row = candidate(session, poll) ?: return null
        val confirmation = coordinator.confirmation(row.message, poll.turn)
        return journal.edit { rows ->
            val now = clock()
            if (row !in rows || coordinator.needsComputer(session)) return@edit null
            if (taken(rows, session, now)) return@edit null
            if (claims.containsLocked(row.message.id)) return@edit null
            if (!claim()) return@edit null
            val message = row.message
            val ticket = "$PROJECT_TICKET${message.id}:${UUID.randomUUID()}"
            rows[rows.indexOf(row)] = row.copy(ticket = ticket, takenAt = now, turn = poll.turn)
            DeliveredSteer(ticket, message.text, confirmation = confirmation)
        }
    }

    private fun candidate(session: String, poll: ProjectPoll): PendingMessage? {
        val candidates = journal.edit { rows ->
            claims.dispatchableLocked(rows.filter { it.message.session == session && it.ticket == null })
        }
        return candidates.firstOrNull { eligible(it, poll) }?.takeUnless { it.turn == poll.turn }
    }

    private fun taken(rows: List<PendingMessage>, session: String, now: Long): Boolean =
        rows.any { it.message.session == session && it.receipt(now).delivery == "taken" }

    private fun eligible(row: PendingMessage, poll: ProjectPoll): Boolean {
        val message = row.message
        if (message.action != SEND && message.action != HURRY) return false
        if (!checks.verified(message) || !checks.matches(message, poll)) return false
        if (!coordinator.admits(message, poll.turn)) return false
        // A surviving queue can be the first read after daemon restart. A reserved native step, in
        // contrast, already went through dispatchable() and may read only the tail inside its deadline.
        return if (coordinator.confirmation(message, poll.turn)?.step != null) {
            available(message)
        } else {
            allowed(message, decisions.inspect(message))
        }
    }

    /** Only the current attempt can be missed. An old or guessed ticket cannot settle its replacement. */
    internal fun record(ticket: String, delivery: SteerDelivery): Boolean {
        val id = ticket.removePrefix(PROJECT_TICKET).substringBefore(':')
        val state = if (delivery == SteerDelivery.ENTERED || delivery == SteerDelivery.UNKNOWN) {
            journal.edit { rows -> rows.firstOrNull { it.ticket == ticket }?.message }?.let(decisions::inspect)
        } else {
            null
        }
        var wake: String? = null
        val found = journal.edit { rows ->
            val index = rows.indexOfFirst { it.ticket == ticket }
            if (index < 0) return@edit journal.settle(ticket, id, delivery)
            val row = rows[index]
            when (delivery) {
                SteerDelivery.ENTERED, SteerDelivery.UNKNOWN ->
                    journal.finish(rows.removeAt(index), delivery.wire, state)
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
            claims.dispatchableLocked(rows.filter { it.ticket == null && it.message.space == space })
                .map { it.message }
        }.filter(checks::verified).filter { allowed(it, decisions.inspect(it)) }
    }

    // Check chat files and helper state outside the admission lock. The same attempt must still be pending.
    private inline fun <T> withTicket(ticket: String, inspect: (PendingMessage) -> T?): T? {
        val row = journal.edit { rows -> rows.singleOrNull { it.ticket == ticket } } ?: return null
        val result = inspect(row) ?: return null
        return journal.edit { rows -> result.takeIf { row in rows } }
    }

    internal fun confirmedBy(ticket: String, event: ProjectHook, poll: ProjectPoll): Boolean =
        withTicket(ticket) { row ->
            val message = row.message
            if (row.turn != poll.turn || message.session != event.session) return@withTicket null
            val proof = coordinator.confirmation(message, poll.turn)
            if (event.confirmation != proof || !checks.matches(message, poll)) return@withTicket null
            checks.verified(message) && available(message)
        } == true

    /** Resolve all tool arguments from the signed, still-pending packet, never the process's echo. */
    internal fun openChoice(ticket: String, bell: HelperBell): ProjectCard? = withTicket(ticket) { row ->
        val message = row.message
        if (message.id != bell.id || message.address() != bell.destination) return@withTicket null
        if (row.turn != bell.recipientTurn || !checks.verified(message)) return@withTicket null
        message.card?.takeIf { it.choice != null && available(message) }
    }

    internal fun ownsTicket(ticket: String, address: ProjectAddress, id: String?): Boolean = journal.edit { rows ->
        val message = rows.singleOrNull { it.ticket == ticket }?.message
        message != null && message.id == id && message.address() == address
    }
}

private class ProjectMessageChecks(
    private val paths: SignedSteerPaths,
    private val verifier: SignedSteerVerifier,
    private val chats: DesktopProjectChatLiveness,
) {
    private val localId = Regex("local_[a-fA-F0-9-]{36}")

    fun matches(message: ProjectMessage, poll: ProjectPoll? = null): Boolean {
        val file = paths.projectFile(message.target) ?: return false
        return chats.matchesProject(file, message.space, message.session) && poll?.owns(file, message.session) != false
    }

    fun valid(message: ProjectMessage): Boolean {
        if (message.action !in setOf(SEND, HURRY, CANCEL)) return false
        if (message.card?.valid() == false) return false
        if (!localId.matches(message.target) || message.text.isBlank()) return false
        return listOf(message.id, message.session, message.space).all(verifier::isValidId)
    }

    fun verified(message: ProjectMessage): Boolean =
        verifier.verifyFields(message.fields(), message.signature)
}
