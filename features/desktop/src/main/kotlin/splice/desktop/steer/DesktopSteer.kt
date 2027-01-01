package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.provider.antigravity.door.DoorInput
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Path

internal const val STEER_STATE_VERSION: Int = 2
private const val DEFAULT_WAIT_FOR_MOD_MS: Long = 1_500L
private const val DEFAULT_POLL_SILENCE_UNKNOWN_MS: Long = 15_000L

/** Delivery state of a signed steering message, exposed by `GET /api/desktop/steer/{id}`. */
public enum class SteerDelivery(public val wire: String) {
    HANDED("handed"),
    ENTERED("entered"),
    MISSED("missed"),
    NOT_ACTIVE("not_active"),
    UNKNOWN("unknown"),
    ;

    internal fun terminal(): Boolean = this == ENTERED || this == MISSED || this == UNKNOWN
}

@Serializable
internal data class AcceptedSteer(
    val id: String,
    val target: String,
    val digest: String,
    val delivery: String,
    val updatedAtMs: Long,
    val aliases: List<String> = emptyList(),
    val owner: String? = null,
    val ticket: String? = null,
    val session: String? = null,
    val peer: Boolean? = null,
)

@Serializable
internal data class SteerStateFile(
    val version: Int = STEER_STATE_VERSION,
    val accepted: Map<String, AcceptedSteer>,
)

/** Notified when the session mod reports a terminal receipt (`entered`, `missed`, or `unknown`). */
public fun interface SteerReceiptListener {
    public operator fun invoke(delivery: SteerDelivery)
}

/** One waiter result. A Stop is sent as a separate wire shape, never as a prompt. */
public data class DeliveredSteer(
    public val id: String,
    public val text: String,
    public val asUser: Boolean = true,
    public val confirmation: CardConfirmation? = null,
    public val stopTurn: String? = null,
)

private data class SteerWaiter(
    val project: ProjectPoll?,
    val delivery: CompletableDeferred<DeliveredSteer?> = CompletableDeferred(),
)

/** Current persisted state of a steering ID, returned by `GET /api/desktop/steer/{id}`. */
public data class SteerStatus(
    public val id: String,
    public val target: String,
    public val delivery: SteerDelivery,
    public val gateway: Boolean = false,
)

/** Result of submitting a Torad Code signed steering message via `/api/desktop/steer`. */
public sealed class SteerSubmission {
    internal fun pendingGateway(): Boolean = this is Duplicate && gateway && delivery == SteerDelivery.HANDED

    public data class Handed(
        public val id: String,
        public val target: String,
        public val aliases: Set<String>,
        public val gateway: Boolean = false,
        public val effect: String? = null,
    ) : SteerSubmission()

    public data class NotActive(
        public val id: String,
        public val target: String,
    ) : SteerSubmission()

    public data class Duplicate(
        public val id: String,
        public val target: String,
        public val delivery: SteerDelivery,
        public val gateway: Boolean = false,
        public val effect: String? = null,
    ) : SteerSubmission()

    public data class Ambiguous(public val id: String, public val target: String) : SteerSubmission()

    public data class IdConflict(public val id: String) : SteerSubmission()

    public data class InvalidInput(public val reason: String) : SteerSubmission()

    public data object InvalidSignature : SteerSubmission()
}

/**
 * Persistent Ed25519-verified mailbox for active Desktop project chats.
 *
 * Torad Code submits signed messages to `POST /api/desktop/steer`. Splice verifies the signature and one-time ID,
 * waits briefly for a live mod waiter (covering the gap between polls), and either hands the message to the active
 * mod (`handed`) or forgets it and returns `not_active` so the caller can retry later or use the window route.
 * The mod reports `entered`, `missed`, or `unknown` via `POST /hooks/steer/receipt`; a `handed` message stays
 * `handed` as long as the mod continues polling, and transitions to `unknown` only once polls stop without a receipt
 * for [pollSilenceUnknownMs]. Only IDs and payload digests are persisted (never message text).
 */
public class DesktopSteer(
    stateFile: Path,
    private val verifier: SignedSteerVerifier,
    private val paths: SignedSteerPaths? = null,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val waitForModMs: Long = DEFAULT_WAIT_FOR_MOD_MS,
    private val pollSilenceUnknownMs: Long = DEFAULT_POLL_SILENCE_UNKNOWN_MS,
    projectDirectory: Path? = null,
    gatewayOwns: GatewayTurnOwner = GatewayTurnOwner { false },
    private val gateway: ActiveDesktopInput? = null,
) {
    private val claims = SteerJournal(stateFile, projectDirectory)
    private val gatewayOwner = GatewayTurnOwner { session ->
        gatewayOwns(session) || !gateway?.matches(session).isNullOrEmpty()
    }
    public val projects: ProjectInbox? = projectDirectory?.let {
        ProjectInbox(it, requireNotNull(paths), verifier, clock, ::offerProject, claims, gatewayOwner)
    }
    private val input = SteerInput(verifier)
    private val routing = GatewaySteer(paths, gateway)
    private val lock = Any()
    private val promotionLock = Any()
    private val waiters = mutableMapOf<String, SteerWaiter>()
    private val lastPollSeenMs = mutableMapOf<String, Long>()
    private val arrivalSignals = mutableListOf<Pair<Set<String>, CompletableDeferred<Unit>>>()
    private val receiptCallbacks = mutableMapOf<String, SteerReceiptListener>()

    /** Verifies [signature] for `(target, id, text)` and hands to a live mod waiter with `asUser = true`, or returns
     *  `NotActive`. Strictly for Torad Code Ed25519-signed user messages. */
    public suspend fun submit(
        target: String,
        id: String,
        text: String,
        signature: String,
        intent: SteerIntent? = null,
    ): SteerSubmission {
        val rejected = if (intent?.withdraw == true) {
            input.refused(target, id, text)
        } else {
            input.refusedSigned(target, id, text, signature)
        }
        if (rejected != null) return rejected
        if (intent != null) {
            if (!intent.valid(verifier, target, id, text)) return SteerSubmission.InvalidSignature
            val active = submitActive(target, id, text, intent)
            if (active != null) return active
        }
        return handToWaiter(target, id, text, asUser = true, onReceipt = null, intent = intent)
    }

    /** The outbox lives in Torad Code. Bind a signed human message to the authenticated, running
     * exchange before considering Desktop's idle route. A second press upgrades that same claim. */
    private fun submitActive(target: String, id: String, text: String, intent: SteerIntent): SteerSubmission? {
        val key = SteerKey(id, target, input.digest(target, text), intent.session)
        val message = GatewayMessage(target, id, text, intent)
        if (paths?.boundFile(target, intent.session) == null) return checkExisting(key) ?: message.inactive
        val ports = gateway?.matches(intent.session).orEmpty()
        val port = ports.singleOrNull() ?: return message.withoutPort(checkExisting(key), ports.isNotEmpty())
        // Capture the legacy v2 recipient before waiting for disk. A signed v3 turn always wins.
        val turn = intent.gatewayTurn ?: port.legacyTurn ?: return checkExisting(key) ?: message.inactive
        return publish(message, key, port, turn, intent.withdraw)
    }

    private fun publish(
        message: GatewayMessage,
        key: SteerKey,
        port: DoorInput,
        turn: String,
        withdraw: Boolean,
    ): SteerSubmission {
        val session = requireNotNull(key.session)
        return synchronized(promotionLock) {
            // One cross-process read/claim. Publish locally before a concurrent promotion can return.
            val result = if (withdraw) {
                checkExisting(key) ?: return@synchronized message.inactive
            } else {
                recordHanded(key, message.aliases, session)
            }
            if (result is SteerSubmission.Handed) {
                message.offer(port, turn, result) { complete(key.id, it, session) }
            } else {
                message.update(port, turn, result)
            }
        }
    }

    /** Hands an authenticated peer message to a live mod waiter with `asUser = false`, or returns `NotActive`.
     *  Never sets `asUser = true`; invokes [onReceipt] when the mod posts a terminal receipt. */
    public suspend fun submitPeer(
        target: String,
        id: String,
        text: String,
        onReceipt: SteerReceiptListener? = null,
    ): SteerSubmission {
        val rejected = input.refused(target, id, text)
        if (rejected != null) return rejected
        return handToWaiter(target, id, text.trim(), asUser = false, onReceipt = onReceipt)
    }

    private suspend fun handToWaiter(
        target: String,
        id: String,
        text: String,
        asUser: Boolean,
        onReceipt: SteerReceiptListener?,
        intent: SteerIntent? = null,
    ): SteerSubmission {
        // A legacy digest may cover trimmed words. A mismatch stays a conflict: the original
        // whitespace cannot be recovered, and the existing ID must never be handed out again.
        val digest = input.digest(target, text)
        val aliases = routing.deliveryAliases(target, intent)
        val key = SteerKey(id, target, digest, intent?.session, peer = !asUser)
        val recipient = intent?.recipient(paths, target)
        priorClaim(key, aliases, recipient)?.let { return it }
        val waiter = takeWaiterOrWait(aliases, recipient)
        var handed: DeliveredSteer? = null
        try {
            if (intent != null) submitActive(target, id, text, intent)?.let { return it }
            legacyConflict(key, aliases)?.let { return it }
            if (waiter == null) return SteerSubmission.NotActive(id, target)
            val ticket = recipient?.ticket
            val recorded = recordHanded(key, aliases, ticket = ticket)
            if (recorded is SteerSubmission.Handed) {
                if (onReceipt != null) {
                    synchronized(lock) { receiptCallbacks[id] = onReceipt }
                }
                handed = DeliveredSteer(ticket ?: id, text, asUser = asUser)
            }
            return recorded
        } finally {
            waiter?.complete(handed)
        }
    }

    // A v1 signature cannot choose between a gateway and a native poll. Check before taking
    // a waiter and again after waiting, outside both the mailbox and journal locks.
    private fun legacyConflict(key: SteerKey, aliases: Set<String>): SteerSubmission? {
        if (key.peer || key.session != null) return null
        if (aliases.none { gatewayOwner(it) }) return null
        return checkExisting(key) ?: SteerSubmission.Ambiguous(key.id, key.target)
    }

    private fun priorClaim(key: SteerKey, aliases: Set<String>, recipient: NativeRecipient?): SteerSubmission? =
        try {
            checkExisting(key) ?: legacyConflict(key, aliases)
        } catch (failure: IOException) {
            synchronized(lock) { removeMatchingWaiterLocked(aliases, recipient) }?.complete(null)
            throw failure
        }

    /** Looks up the current delivery state of [id]; `handed` stays `handed` while polls continue, else `unknown`. */
    public fun status(id: String): SteerStatus? {
        if (id.isBlank()) return null
        val now = clock()
        val existing = claims.entries()[id] ?: return null
        val effective = resolveDelivery(existing, now)
        return SteerStatus(existing.id, existing.target, effective, gateway = existing.owner != null)
    }

    /** Match a pre-upgrade handoff against its original payload, never just its ID or the current chat title. */
    internal fun acceptedPeer(mail: DesktopProjectMail): ProjectSteerHandoff? {
        val accepted = claims.entries()
        val entry = accepted[mail.steerId]?.takeIf { it.target == mail.peer && it.peer != false } ?: return null
        val text = mail.formats.firstOrNull { input.digest(mail.peer, it.trim()) == entry.digest } ?: return null
        // Untagged legacy prompts were indistinguishable by content. One UUID can satisfy only one handoff.
        val earlier = if (text == mail.formatted) {
            0
        } else {
            accepted.values.takeWhile { it.id != entry.id }.count {
                // An UNKNOWN handoff may have produced no plugin command and fallen back to wake.
                it.digest == entry.digest && it.delivery == SteerDelivery.ENTERED.wire
            }
        }
        val enteredAt = entry.updatedAtMs.takeIf { entry.delivery == SteerDelivery.ENTERED.wire }
        return ProjectSteerHandoff(text, earlier, enteredAt)
    }

    /** Inbox acknowledgement stops delivery retries, but it is not a receipt for an outstanding handoff. */
    internal fun followEntry(id: String, listener: SteerReceiptListener) {
        synchronized(lock) { receiptCallbacks[id] = listener }
        val current = claims.entries()[id]?.delivery
        if (current == SteerDelivery.HANDED.wire || current == SteerDelivery.UNKNOWN.wire) return
        val removed = synchronized(lock) { receiptCallbacks.remove(id, listener) }
        if (removed && current == SteerDelivery.ENTERED.wire) listener(SteerDelivery.ENTERED)
    }

    /** A later positive receipt settles an uncertain handoff. Nothing can undo a confirmed start. */
    public fun recordReceipt(id: String, delivery: SteerDelivery): Boolean {
        if (id.isBlank() || !delivery.terminal()) return false
        if (id.startsWith(PROJECT_TICKET)) return projects?.record(id, delivery) == true
        return complete(id, delivery, null)
    }

    private fun complete(id: String, delivery: SteerDelivery, owner: String?): Boolean {
        return claims.complete(id, delivery, owner, input, clock()) { original ->
            val callback = synchronized(lock) {
                if (delivery == SteerDelivery.UNKNOWN) receiptCallbacks[original] else receiptCallbacks.remove(original)
            }
            callback?.invoke(delivery)
        }
    }

    /** Immediately removes any held long-poll waiter for [sessionId] when its main turn completes. */
    public fun markIdle(sessionId: String, turn: String? = null) {
        if (sessionId.isBlank()) return
        val removed = synchronized(lock) {
            if (waiters[sessionId]?.project?.turn != turn) return
            lastPollSeenMs.remove(sessionId)
            waiters.remove(sessionId)
        }
        removed?.delivery?.complete(null)
    }

    /** The live poll supplies the turn, never the phone's guess about which turn is running. */
    public fun control(request: ProjectControl): ProjectResult {
        val inbox = projects ?: return ProjectResult.Absent
        val session = request.chat.session
        val poll = synchronized(lock) { waiters[session]?.project }
        val result = inbox.controls.apply(request, poll)
        if (result !is ProjectControlStatus) return result
        if (result.status == PROJECT_STOPPING) offerProject(session)
        if (request.action == "status") {
            val ports = gateway?.matches(session).orEmpty()
            if (ports.isNotEmpty()) return result.copy(turn = null, gatewayTurn = ports.singleOrNull()?.turn)
        }
        return result
    }

    /** Whether a live session mod is currently holding a `/hooks/steer/next` request for [sessionId]. */
    public fun isListening(sessionId: String): Boolean = synchronized(lock) { sessionId in waiters }

    /**
     * Holds a long-poll request for [sessionId] up to [timeoutMs] waiting for a verified message.
     * Supersedes any older held request for the same [sessionId] (e.g. after a mod reload). Once a message has been
     * picked for this request, it waits past [timeoutMs] for the handoff to be recorded.
     */
    public suspend fun takeNext(
        sessionId: String,
        timeoutMs: Long = 25_000L,
        project: ProjectPoll? = null,
    ): DeliveredSteer? {
        if (sessionId.isBlank()) return null
        val waiter = SteerWaiter(project)
        val deferred = waiter.delivery
        var superseded: SteerWaiter?
        val toNotify: List<CompletableDeferred<Unit>>
        val startedAt = clock()
        synchronized(lock) {
            if (paths?.canReplace(sessionId, waiters[sessionId]?.project, project) == false) return null
            lastPollSeenMs[sessionId] = startedAt
            superseded = waiters.put(sessionId, waiter)
            toNotify = arrivalSignals.filter { (aliases, _) -> sessionId in aliases }.map { it.second }
        }
        superseded?.delivery?.complete(null)
        toNotify.forEach { it.complete(Unit) }
        return try {
            offerProject(sessionId)
            val taken = withTimeoutOrNull(timeoutMs) { deferred.await() }
            // Whoever takes a waiter out of the map always completes it.
            if (taken != null || withdraw(sessionId, waiter)) taken else deferred.await()
        } finally {
            withdraw(sessionId, waiter)
        }
    }

    /** Claim only after finding a verified queued message. Publish only after the claim is on disk. */
    private fun offerProject(session: String) {
        val waiter = synchronized(lock) { waiters[session] } ?: return
        val poll = waiter.project ?: return
        var claimed = false
        var item: DeliveredSteer? = null
        try {
            item = projects?.take(session, poll) {
                claimed = withdraw(session, waiter)
                claimed
            }
        } catch (failure: IOException) {
            // The management route reports broken storage. It must not take peer and ordinary steer down too.
            HandledFailures.recordTypeOnly("desktop.project.poll", failure)
        } catch (failure: UncheckedIOException) {
            HandledFailures.recordTypeOnly("desktop.project.scan", failure)
        } finally {
            if (claimed) waiter.delivery.complete(item)
        }
    }

    /** Stops [waiter] from being picked; false when it is no longer waiting to be. */
    private fun withdraw(sessionId: String, waiter: SteerWaiter): Boolean {
        val endedAt = clock()
        return synchronized(lock) {
            val waiting = waiters.remove(sessionId, waiter)
            if (waiting) lastPollSeenMs[sessionId] = endedAt
            waiting
        }
    }

    private suspend fun takeWaiterOrWait(
        aliases: Set<String>,
        recipient: NativeRecipient?,
    ): CompletableDeferred<DeliveredSteer?>? {
        val signal = CompletableDeferred<Unit>()
        val entry = (recipient?.let { setOf(it.session) } ?: aliases) to signal
        synchronized(lock) {
            val found = removeMatchingWaiterLocked(aliases, recipient)
            if (found != null || waitForModMs <= 0L) return found
            arrivalSignals += entry
        }
        return try {
            withTimeoutOrNull(waitForModMs) { signal.await() }
            synchronized(lock) { removeMatchingWaiterLocked(aliases, recipient) }
        } finally {
            synchronized(lock) { arrivalSignals.remove(entry) }
        }
    }

    private fun removeMatchingWaiterLocked(
        aliases: Set<String>,
        recipient: NativeRecipient?,
    ): CompletableDeferred<DeliveredSteer?>? {
        val key = recipient?.session ?: aliases.firstOrNull { it in waiters } ?: return null
        val waiter = waiters[key] ?: return null
        if (recipient != null && !recipient.owns(waiter.project)) return null
        lastPollSeenMs[key] = clock()
        return waiters.remove(key)?.delivery
    }

    private fun checkExisting(key: SteerKey): SteerSubmission? {
        val now = clock()
        return claims.admit(key, null) { resolveDelivery(it, now) }
    }

    private fun recordHanded(
        key: SteerKey,
        aliases: Set<String>,
        owner: String? = null,
        ticket: String? = null,
    ): SteerSubmission {
        val now = clock()
        val accepted = AcceptedSteer(
            key.id,
            key.target,
            key.digest,
            SteerDelivery.HANDED.wire,
            now,
            aliases.toList(),
            owner,
            ticket,
            key.session,
            key.peer,
        )
        // A concurrent submit may have won while this one waited for a poll.
        return claims.admit(key, accepted) { resolveDelivery(it, now) }
            ?: SteerSubmission.Handed(key.id, key.target, aliases, owner != null)
    }

    private fun resolveDelivery(entry: AcceptedSteer, nowMs: Long): SteerDelivery {
        val parsed = SteerDelivery.entries.firstOrNull { it.wire == entry.delivery } ?: SteerDelivery.UNKNOWN
        if (parsed != SteerDelivery.HANDED) return parsed
        if (entry.owner != null) {
            return routing.delivery(entry, nowMs - entry.updatedAtMs < pollSilenceUnknownMs)
        }
        val keys = if (entry.aliases.isNotEmpty()) entry.aliases else listOf(entry.target)
        return synchronized(lock) {
            if (keys.any { it in waiters }) return@synchronized SteerDelivery.HANDED
            val lastSeen = keys.mapNotNull { lastPollSeenMs[it] }.maxOrNull() ?: entry.updatedAtMs
            if (nowMs - lastSeen >= pollSilenceUnknownMs) SteerDelivery.UNKNOWN else SteerDelivery.HANDED
        }
    }
}
