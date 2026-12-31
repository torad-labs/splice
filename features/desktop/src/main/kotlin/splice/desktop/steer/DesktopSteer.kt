package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.provider.antigravity.door.DoorInput
import splice.provider.antigravity.door.DoorInputResult
import splice.storage.io.SecureFile
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private const val STEER_STATE_VERSION: Int = 2
private const val STEER_RETENTION_MS: Long = 7L * 24L * 60L * 60L * 1000L
private const val DEFAULT_WAIT_FOR_MOD_MS: Long = 1_500L
private const val DEFAULT_POLL_SILENCE_UNKNOWN_MS: Long = 15_000L

/** Delivery state of a signed steering message, exposed by `GET /api/desktop/steer/{id}`. */
public enum class SteerDelivery(public val wire: String) {
    HANDED("handed"),
    ENTERED("entered"),
    MISSED("missed"),
    NOT_ACTIVE("not_active"),
    UNKNOWN("unknown"),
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
)

@Serializable
internal data class SteerStateFile(
    val version: Int = STEER_STATE_VERSION,
    val accepted: Map<String, AcceptedSteer> = emptyMap(),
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
    public data class Handed(
        public val id: String,
        public val target: String,
        public val aliases: Set<String>,
        public val gateway: Boolean = false,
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
    ) : SteerSubmission()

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
    private val stateFile: Path,
    private val verifier: SignedSteerVerifier,
    private val paths: SignedSteerPaths? = null,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val waitForModMs: Long = DEFAULT_WAIT_FOR_MOD_MS,
    private val pollSilenceUnknownMs: Long = DEFAULT_POLL_SILENCE_UNKNOWN_MS,
    projectDirectory: Path? = null,
    gatewayOwns: GatewayTurnOwner = GatewayTurnOwner { false },
    private val gateway: ActiveDesktopInput? = null,
) {
    public val projects: ProjectInbox? = projectDirectory?.let {
        ProjectInbox(it, requireNotNull(paths), verifier, clock, ::offerProject) { session ->
            gatewayOwns(session) || gateway?.forSession(session) != null
        }
    }
    private val input = SteerInput(verifier)
    private val lock = Any()
    private val compactJson = SpliceJson.ignoreUnknown
    private val prettyJson = SpliceJson.pretty
    private val waiters = mutableMapOf<String, SteerWaiter>()
    private val lastPollSeenMs = mutableMapOf<String, Long>()
    private val arrivalSignals = mutableListOf<Pair<Set<String>, CompletableDeferred<Unit>>>()
    private val receiptCallbacks = mutableMapOf<String, SteerReceiptListener>()

    private var state: SteerStateFile = load()

    /** Verifies [signature] for `(target, id, text)` and hands to a live mod waiter with `asUser = true`, or returns
     *  `NotActive`. Strictly for Torad Code Ed25519-signed user messages. */
    public suspend fun submit(
        target: String,
        id: String,
        text: String,
        signature: String,
        intent: SteerIntent? = null,
    ): SteerSubmission {
        val rejected = if (intent?.priority == "withdraw") {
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
        val digest = input.digest(target, text)
        val known = checkExisting(id, target, digest)
        if (known != null && (known !is SteerSubmission.Duplicate || !known.gateway ||
                known.delivery != SteerDelivery.HANDED)) return known
        if (paths?.boundSession(target) != intent.session) return known ?: SteerSubmission.NotActive(id, target)
        val port = gateway?.forSession(intent.session)
        if (port == null) {
            return if (intent.priority == "withdraw") known ?: SteerSubmission.NotActive(id, target) else known
        }
        return synchronized(lock) {
            // The first claim must be visible to the ACP reader before a concurrent upgrade can return.
            handToGateway(target, id, text, intent, digest, port)
        }
    }

    private fun handToGateway(
        target: String,
        id: String,
        text: String,
        intent: SteerIntent,
        digest: String,
        port: DoorInput,
    ): SteerSubmission {
        val known = knownLocked(id, target, digest, clock())
        if (known == null && intent.priority == "withdraw") return SteerSubmission.NotActive(id, target)
        val claimed = known ?: recordHanded(id, target, digest, setOf(target, intent.session), intent.session)
        if (claimed is SteerSubmission.Duplicate && claimed.gateway && claimed.delivery == SteerDelivery.HANDED) {
            if (intent.priority == "now") port.hurry(id)
            if (intent.priority == "withdraw" && port.withdraw(id)) return claimed.copy(delivery = SteerDelivery.MISSED)
        }
        if (claimed !is SteerSubmission.Handed) return claimed
        val offered = port.offer(id, text, intent.priority == "now") { result ->
            val delivery = when (result) {
                DoorInputResult.ENTERED -> SteerDelivery.ENTERED
                DoorInputResult.MISSED -> SteerDelivery.MISSED
                DoorInputResult.UNKNOWN -> SteerDelivery.UNKNOWN
            }
            complete(id, delivery, intent.session)
        }
        if (offered) return claimed
        complete(id, SteerDelivery.MISSED, intent.session)
        return SteerSubmission.Duplicate(id, target, SteerDelivery.MISSED, gateway = true)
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
        return handToWaiter(target, id, text, asUser = false, onReceipt = onReceipt)
    }

    private suspend fun handToWaiter(
        target: String,
        id: String,
        text: String,
        asUser: Boolean,
        onReceipt: SteerReceiptListener?,
        intent: SteerIntent? = null,
    ): SteerSubmission {
        val normalizedText = if (intent == null) text.trim() else text
        val digest = input.digest(target, normalizedText)
        val aliases = if (intent == null) {
            paths?.resolveAliases(target) ?: setOf(target)
        } else {
            setOf(target, intent.session)
        }
        val precheck = checkExisting(id, target, digest)
        if (precheck != null) return precheck

        val waiter = takeWaiterOrWait(aliases)
        var handed: DeliveredSteer? = null
        try {
            if (intent != null) submitActive(target, id, text, intent)?.let { return it }
            if (waiter == null) return SteerSubmission.NotActive(id, target)
            val recorded = recordHanded(id, target, digest, aliases)
            if (recorded is SteerSubmission.Handed) {
                if (onReceipt != null) {
                    synchronized(lock) { receiptCallbacks[id] = onReceipt }
                }
                handed = DeliveredSteer(id, normalizedText, asUser = asUser)
            }
            return recorded
        } finally {
            waiter?.complete(handed)
        }
    }

    /** Looks up the current delivery state of [id]; `handed` stays `handed` while polls continue, else `unknown`. */
    public fun status(id: String): SteerStatus? {
        if (id.isBlank()) return null
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return null
            val effective = resolveDeliveryLocked(existing, now)
            return SteerStatus(existing.id, existing.target, effective, gateway = existing.owner != null)
        }
    }

    /** Match a pre-upgrade handoff against its original payload, never just its ID or the current chat title. */
    internal fun acceptedPeer(mail: DesktopProjectMail): ProjectSteerHandoff? = synchronized(lock) {
        val entry = state.accepted[mail.steerId]?.takeIf { it.target == mail.peer } ?: return null
        val text = mail.formats.firstOrNull { input.digest(mail.peer, it.trim()) == entry.digest } ?: return null
        // Untagged legacy prompts were indistinguishable by content. One UUID can satisfy only one handoff.
        val earlier = if (text == mail.formatted) {
            0
        } else {
            state.accepted.values.takeWhile { it.id != entry.id }.count {
                // An UNKNOWN handoff may have produced no plugin command and fallen back to wake.
                it.digest == entry.digest && it.delivery == SteerDelivery.ENTERED.wire
            }
        }
        val enteredAt = entry.updatedAtMs.takeIf { entry.delivery == SteerDelivery.ENTERED.wire }
        ProjectSteerHandoff(text, earlier, enteredAt)
    }

    /** Inbox acknowledgement stops delivery retries, but it is not a receipt for an outstanding handoff. */
    internal fun followEntry(id: String, listener: SteerReceiptListener) {
        val entered = synchronized(lock) {
            val current = state.accepted[id] ?: return
            if (current.delivery == SteerDelivery.ENTERED.wire) {
                true
            } else {
                receiptCallbacks[id] = listener
                false
            }
        }
        if (entered) listener(SteerDelivery.ENTERED)
    }

    /** A later positive receipt settles an uncertain handoff. Nothing can undo a confirmed start. */
    public fun recordReceipt(id: String, delivery: SteerDelivery): Boolean {
        if (id.isBlank() || !isTerminalReceipt(delivery)) return false
        if (id.startsWith(PROJECT_TICKET)) return projects?.record(id, delivery) == true
        return complete(id, delivery, null)
    }

    private fun complete(id: String, delivery: SteerDelivery, owner: String?): Boolean {
        val now = clock()
        var callback: SteerReceiptListener? = null
        val ok = synchronized(lock) {
            val existing = state.accepted[id] ?: return false
            if (existing.owner != owner) return false
            val lateEntry = delivery == SteerDelivery.ENTERED && existing.delivery == SteerDelivery.UNKNOWN.wire
            if (existing.delivery != SteerDelivery.HANDED.wire && !lateEntry) return true
            val updated = existing.copy(delivery = delivery.wire, updatedAtMs = now)
            state = pruneAndSaveLocked(state.accepted + (id to updated), now)
            callback = if (delivery == SteerDelivery.UNKNOWN) receiptCallbacks[id] else receiptCallbacks.remove(id)
            true
        }
        callback?.invoke(delivery)
        return ok
    }

    private fun isTerminalReceipt(delivery: SteerDelivery): Boolean =
        delivery == SteerDelivery.ENTERED || delivery == SteerDelivery.MISSED || delivery == SteerDelivery.UNKNOWN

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
        if (result is ProjectControlStatus && result.status == PROJECT_STOPPING) offerProject(session)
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

    private suspend fun takeWaiterOrWait(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? {
        val immediate = removeMatchingWaiter(aliases)
        if (immediate != null || waitForModMs <= 0L) return immediate
        val signal = CompletableDeferred<Unit>()
        val entry = aliases to signal
        synchronized(lock) {
            val found = removeMatchingWaiterLocked(aliases)
            if (found != null) return found
            arrivalSignals += entry
        }
        return try {
            withTimeoutOrNull(waitForModMs) { signal.await() }
            removeMatchingWaiter(aliases)
        } finally {
            synchronized(lock) { arrivalSignals.remove(entry) }
        }
    }

    private fun removeMatchingWaiter(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? =
        synchronized(lock) { removeMatchingWaiterLocked(aliases) }

    private fun removeMatchingWaiterLocked(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? {
        val key = aliases.firstOrNull { it in waiters } ?: return null
        lastPollSeenMs[key] = clock()
        return waiters.remove(key)?.delivery
    }

    private fun checkExisting(id: String, target: String, digest: String): SteerSubmission? {
        val now = clock()
        return synchronized(lock) { knownLocked(id, target, digest, now) }
    }

    /** What an [id] accepted before answers now, or null when it is new. */
    private fun knownLocked(id: String, target: String, digest: String, now: Long): SteerSubmission? {
        val existing = state.accepted[id] ?: return null
        if (existing.target != target || existing.digest != digest) return SteerSubmission.IdConflict(id)
        return SteerSubmission.Duplicate(id, target, resolveDeliveryLocked(existing, now), existing.owner != null)
    }

    private fun recordHanded(
        id: String,
        target: String,
        digest: String,
        aliases: Set<String>,
        owner: String? = null,
    ): SteerSubmission {
        val now = clock()
        synchronized(lock) {
            // Another submission of this ID may have been recorded while this one waited for a poll.
            knownLocked(id, target, digest, now)?.let { return it }
            val accepted = AcceptedSteer(id, target, digest, SteerDelivery.HANDED.wire, now, aliases.toList(), owner)
            state = pruneAndSaveLocked(state.accepted + (id to accepted), now)
            return SteerSubmission.Handed(id, target, aliases, owner != null)
        }
    }

    private fun resolveDeliveryLocked(entry: AcceptedSteer, nowMs: Long): SteerDelivery {
        val parsed = SteerDelivery.entries.firstOrNull { it.wire == entry.delivery } ?: SteerDelivery.UNKNOWN
        if (parsed != SteerDelivery.HANDED) return parsed
        if (entry.owner != null) {
            val alive = gateway?.forSession(entry.owner)?.owns(entry.id) == true
            return if (alive || nowMs - entry.updatedAtMs < pollSilenceUnknownMs) parsed else SteerDelivery.UNKNOWN
        }
        val keys = if (entry.aliases.isNotEmpty()) entry.aliases else listOf(entry.target)
        if (keys.any { it in waiters }) return SteerDelivery.HANDED
        val lastSeen = keys.mapNotNull { lastPollSeenMs[it] }.maxOrNull() ?: entry.updatedAtMs
        return if (nowMs - lastSeen >= pollSilenceUnknownMs) SteerDelivery.UNKNOWN else SteerDelivery.HANDED
    }

    private fun pruneAndSaveLocked(entries: Map<String, AcceptedSteer>, nowMs: Long): SteerStateFile {
        val cutoff = nowMs - STEER_RETENTION_MS
        val kept = entries.filterValues { it.updatedAtMs >= cutoff }
        receiptCallbacks.keys.retainAll(kept.keys)
        val next = SteerStateFile(version = STEER_STATE_VERSION, accepted = kept)
        save(next)
        return next
    }

    private fun load(): SteerStateFile {
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) return SteerStateFile()
        return try {
            compactJson.decodeFromString(SteerStateFile.serializer(), Files.readString(stateFile))
        } catch (failure: IOException) {
            HandledFailures.record("desktop.steer.load_io", failure)
            SteerStateFile()
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("desktop.steer.load_parse", failure)
            SteerStateFile()
        }
    }

    private fun save(next: SteerStateFile) {
        SecureFile.writeAtomic0600(
            stateFile,
            prettyJson.encodeToString(SteerStateFile.serializer(), next) + "\n",
        )
    }
}
