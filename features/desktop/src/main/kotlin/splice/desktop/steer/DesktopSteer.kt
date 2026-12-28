package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

private const val STEER_STATE_VERSION: Int = 2
private const val STEER_RETENTION_MS: Long = 7L * 24L * 60L * 60L * 1000L
private const val DEFAULT_WAIT_FOR_MOD_MS: Long = 1_500L
private const val DEFAULT_HANDED_UNKNOWN_MS: Long = 15_000L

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
)

@Serializable
internal data class SteerStateFile(
    val version: Int = STEER_STATE_VERSION,
    val accepted: Map<String, AcceptedSteer> = emptyMap(),
)

/** A verified steering message claimed by a live session mod for delivery via `$.prompt.submit`. */
public data class DeliveredSteer(
    public val id: String,
    public val text: String,
)

/** Current persisted state of a steering ID, returned by `GET /api/desktop/steer/{id}`. */
public data class SteerStatus(
    public val id: String,
    public val target: String,
    public val delivery: SteerDelivery,
)

/** Result of submitting a Torad Code signed steering message via `/api/desktop/steer`. */
public sealed class SteerSubmission {
    public data class Handed(
        public val id: String,
        public val target: String,
        public val aliases: Set<String>,
    ) : SteerSubmission()

    public data class NotActive(
        public val id: String,
        public val target: String,
    ) : SteerSubmission()

    public data class Duplicate(
        public val id: String,
        public val target: String,
        public val delivery: SteerDelivery,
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
 * mod (`handed`) or keeps nothing and returns `not_active` so the caller can use the window route without risking a
 * duplicate. The mod reports `entered` or `missed` via `POST /hooks/steer/receipt`; an unconfirmed `handed` message
 * becomes `unknown` after [handedUnknownAfterMs]. Only IDs and payload digests are persisted (never message text).
 */
public class DesktopSteer(
    private val stateFile: Path,
    private val verifier: SignedSteerVerifier,
    private val paths: SignedSteerPaths? = null,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val waitForModMs: Long = DEFAULT_WAIT_FOR_MOD_MS,
    private val handedUnknownAfterMs: Long = DEFAULT_HANDED_UNKNOWN_MS,
) {
    private val lock = Any()
    private val compactJson = SpliceJson.ignoreUnknown
    private val prettyJson = SpliceJson.pretty
    private val waiters = mutableMapOf<String, CompletableDeferred<DeliveredSteer?>>()
    private val arrivalSignals = mutableListOf<Pair<Set<String>, CompletableDeferred<Unit>>>()

    private var state: SteerStateFile = load()

    /** Verifies [signature] for `(target, id, text)` and hands to a live mod waiter, or returns `NotActive`. */
    public suspend fun submit(
        target: String,
        id: String,
        text: String,
        signature: String,
    ): SteerSubmission {
        val rejected = validateSubmission(target, id, text, signature)
        if (rejected != null) return rejected
        val normalizedText = text.trim()
        val digest = payloadDigest(target, normalizedText)
        val aliases = paths?.resolveAliases(target) ?: setOf(target)
        val precheck = checkExisting(id, target, digest)
        if (precheck != null) return precheck

        val waiter = takeWaiterOrWait(aliases)
        if (waiter == null) {
            return recordOutcome(id, target, digest, SteerDelivery.NOT_ACTIVE, SteerSubmission.NotActive(id, target))
        }
        val recorded = recordOutcome(
            id,
            target,
            digest,
            SteerDelivery.HANDED,
            SteerSubmission.Handed(id, target, aliases),
        )
        if (recorded is SteerSubmission.Handed) {
            waiter.complete(DeliveredSteer(id, normalizedText))
        } else {
            waiter.complete(null)
        }
        return recorded
    }

    /** Looks up the current delivery state of [id], promoting a stale `handed` entry to `unknown`. */
    public fun status(id: String): SteerStatus? {
        if (id.isBlank()) return null
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return null
            val effective = resolveDelivery(existing, now)
            return SteerStatus(existing.id, existing.target, effective)
        }
    }

    /** Records a terminal delivery receipt (`entered`, `missed`, or `unknown`) reported by the session mod. */
    public fun recordReceipt(id: String, delivery: SteerDelivery): Boolean {
        if (id.isBlank() || !isTerminalReceipt(delivery)) return false
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return false
            if (existing.delivery != SteerDelivery.HANDED.wire) return true
            val updated = existing.copy(delivery = delivery.wire, updatedAtMs = now)
            state = pruneAndSaveLocked(state.accepted + (id to updated), now)
            return true
        }
    }

    private fun isTerminalReceipt(delivery: SteerDelivery): Boolean =
        delivery == SteerDelivery.ENTERED || delivery == SteerDelivery.MISSED || delivery == SteerDelivery.UNKNOWN

    /** Immediately removes any held long-poll waiter for [sessionId] when its main turn completes. */
    public fun markIdle(sessionId: String) {
        if (sessionId.isBlank()) return
        val removed = synchronized(lock) { waiters.remove(sessionId) }
        removed?.complete(null)
    }

    /** Whether a live session mod is currently holding a `/hooks/steer/next` request for [sessionId]. */
    public fun isListening(sessionId: String): Boolean = synchronized(lock) { sessionId in waiters }

    /**
     * Holds a long-poll request for [sessionId] up to [timeoutMs] waiting for a verified message.
     * Supersedes any older held request for the same [sessionId] (e.g. after a mod reload).
     */
    public suspend fun takeNext(sessionId: String, timeoutMs: Long = 25_000L): DeliveredSteer? {
        if (sessionId.isBlank()) return null
        val deferred = CompletableDeferred<DeliveredSteer?>()
        var superseded: CompletableDeferred<DeliveredSteer?>?
        val toNotify: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            superseded = waiters.put(sessionId, deferred)
            toNotify = arrivalSignals.filter { (aliases, _) -> sessionId in aliases }.map { it.second }
        }
        superseded?.complete(null)
        toNotify.forEach { it.complete(Unit) }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            synchronized(lock) {
                if (waiters[sessionId] === deferred) waiters.remove(sessionId)
            }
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
        return waiters.remove(key)
    }

    private fun checkExisting(id: String, target: String, digest: String): SteerSubmission? {
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return null
            return if (existing.digest == digest) {
                SteerSubmission.Duplicate(id, target, resolveDelivery(existing, now))
            } else {
                SteerSubmission.IdConflict(id)
            }
        }
    }

    private fun recordOutcome(
        id: String,
        target: String,
        digest: String,
        delivery: SteerDelivery,
        outcome: SteerSubmission,
    ): SteerSubmission {
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id]
            if (existing != null) {
                return if (existing.digest == digest) {
                    SteerSubmission.Duplicate(id, target, resolveDelivery(existing, now))
                } else {
                    SteerSubmission.IdConflict(id)
                }
            }
            val accepted = AcceptedSteer(id, target, digest, delivery.wire, now)
            state = pruneAndSaveLocked(state.accepted + (id to accepted), now)
            return outcome
        }
    }

    private fun resolveDelivery(entry: AcceptedSteer, nowMs: Long): SteerDelivery {
        val parsed = SteerDelivery.entries.firstOrNull { it.wire == entry.delivery } ?: SteerDelivery.UNKNOWN
        if (parsed == SteerDelivery.HANDED && nowMs - entry.updatedAtMs >= handedUnknownAfterMs) {
            return SteerDelivery.UNKNOWN
        }
        return parsed
    }

    private fun validateSubmission(target: String, id: String, text: String, signature: String): SteerSubmission? =
        when {
            target.isBlank() -> SteerSubmission.InvalidInput("target is required")
            !verifier.isValidId(id) -> SteerSubmission.InvalidInput("id must match $STEER_ID_PATTERN")
            text.trim().isEmpty() -> SteerSubmission.InvalidInput("text is required")
            signature.isBlank() -> SteerSubmission.InvalidInput("signature is required")
            !verifier.verify(target, id, text, signature) -> SteerSubmission.InvalidSignature
            else -> null
        }

    private fun payloadDigest(target: String, normalizedText: String): String {
        val bytes = "$target\u0000$normalizedText".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun pruneAndSaveLocked(entries: Map<String, AcceptedSteer>, nowMs: Long): SteerStateFile {
        val cutoff = nowMs - STEER_RETENTION_MS
        val kept = entries.filterValues { it.updatedAtMs >= cutoff }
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
