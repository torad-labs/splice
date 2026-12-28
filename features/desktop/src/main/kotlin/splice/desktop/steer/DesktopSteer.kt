package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private const val STEER_STATE_VERSION: Int = 1

@Serializable
internal data class AcceptedSteer(
    val id: String,
    val target: String,
    val text: String,
    val aliases: List<String>,
    val delivered: Boolean = false,
)

@Serializable
internal data class PendingSteer(
    val id: String,
    val target: String,
    val text: String,
    val aliases: List<String>,
)

@Serializable
internal data class SteerStateFile(
    val version: Int = STEER_STATE_VERSION,
    val accepted: Map<String, AcceptedSteer> = emptyMap(),
    val pending: List<PendingSteer> = emptyList(),
)

/** A verified steering message claimed by a live session mod for delivery via `$.prompt.submit`. */
public data class DeliveredSteer(
    public val id: String,
    public val text: String,
)

/** Result of submitting a Torad Code signed steering message via `/api/desktop/steer`. */
public sealed class SteerSubmission {
    public data class Queued(
        public val id: String,
        public val target: String,
        public val aliases: Set<String>,
        public val active: Boolean,
    ) : SteerSubmission()

    public data class Duplicate(
        public val id: String,
        public val target: String,
        public val delivered: Boolean,
    ) : SteerSubmission()

    public data class IdConflict(public val id: String) : SteerSubmission()

    public data class InvalidInput(public val reason: String) : SteerSubmission()

    public data object InvalidSignature : SteerSubmission()
}

/**
 * Persistent Ed25519-verified mailbox for Desktop project chats.
 *
 * Torad Code submits signed messages to `/api/desktop/steer`. Splice verifies the signature and one-time ID before
 * queueing or waking a live mod's held `/hooks/steer/next` request. Each verified message is marked delivered on disk
 * before leaving Splice, so it goes in at most once across mod reloads, Splice restarts, and chat restarts.
 */
public class DesktopSteer(
    private val stateFile: Path,
    private val verifier: SignedSteerVerifier,
    private val paths: SignedSteerPaths? = null,
) {
    private val lock = Any()
    private val compactJson = SpliceJson.ignoreUnknown
    private val prettyJson = SpliceJson.pretty
    private val waiters = mutableMapOf<String, CompletableDeferred<DeliveredSteer?>>()

    private var state: SteerStateFile = load()

    /** Verifies [signature] for `(target, id, text)` and queues or immediately wakes a listening session mod. */
    public fun submit(
        target: String,
        id: String,
        text: String,
        signature: String,
        sessionId: String? = null,
    ): SteerSubmission {
        val rejected = validateSubmission(target, id, text, signature)
        if (rejected != null) return rejected
        val normalizedText = text.trim()
        var wake: Pair<CompletableDeferred<DeliveredSteer?>, DeliveredSteer>? = null
        val submission = synchronized(lock) {
            val existing = state.accepted[id]
            if (existing != null) {
                duplicateOrConflict(existing, id, target, normalizedText)
            } else {
                val aliases = resolveAliases(target, sessionId)
                val (result, toWake) = recordAndMatchWaiterLocked(id, target, normalizedText, aliases)
                wake = toWake
                result
            }
        }
        wake?.let { (deferred, delivered) -> deferred.complete(delivered) }
        return submission
    }

    /** Whether a live session mod is currently holding a `/hooks/steer/next` request for [sessionId]. */
    public fun isListening(sessionId: String): Boolean = synchronized(lock) { sessionId in waiters }

    /**
     * Claims the next verified message for [sessionId], or holds the request up to [timeoutMs] waiting for one.
     * Supersedes any older held request for the same [sessionId] (e.g. after a mod reload).
     */
    public suspend fun takeNext(sessionId: String, timeoutMs: Long = 25_000L): DeliveredSteer? {
        if (sessionId.isBlank()) return null
        val deferred = CompletableDeferred<DeliveredSteer?>()
        var superseded: CompletableDeferred<DeliveredSteer?>? = null
        val immediate: DeliveredSteer?
        synchronized(lock) {
            immediate = claimPendingLocked(sessionId)
            if (immediate == null) {
                superseded = waiters.put(sessionId, deferred)
            }
        }
        superseded?.complete(null)
        if (immediate != null) return immediate
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            synchronized(lock) {
                if (waiters[sessionId] === deferred) waiters.remove(sessionId)
            }
        }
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

    private fun duplicateOrConflict(
        existing: AcceptedSteer,
        id: String,
        target: String,
        normalizedText: String,
    ): SteerSubmission = if (existing.target == target && existing.text == normalizedText) {
        SteerSubmission.Duplicate(id, target, existing.delivered)
    } else {
        SteerSubmission.IdConflict(id)
    }

    private fun resolveAliases(target: String, sessionId: String?): Set<String> =
        paths?.resolveAliases(target, sessionId)
            ?: linkedSetOf(target).apply { if (!sessionId.isNullOrBlank()) add(sessionId) }

    private fun recordAndMatchWaiterLocked(
        id: String,
        target: String,
        normalizedText: String,
        aliases: Set<String>,
    ): Pair<SteerSubmission, Pair<CompletableDeferred<DeliveredSteer?>, DeliveredSteer>?> {
        val matchingWaiterKey = aliases.firstOrNull { it in waiters }
        if (matchingWaiterKey != null) {
            val waiter = waiters.remove(matchingWaiterKey)
            val accepted = AcceptedSteer(id, target, normalizedText, aliases.toList(), delivered = true)
            state = state.copy(accepted = state.accepted + (id to accepted))
            save(state)
            val wake = waiter?.let { it to DeliveredSteer(id, normalizedText) }
            return SteerSubmission.Queued(id, target, aliases, active = true) to wake
        }
        val accepted = AcceptedSteer(id, target, normalizedText, aliases.toList(), delivered = false)
        val pending = PendingSteer(id, target, normalizedText, aliases.toList())
        state = state.copy(
            accepted = state.accepted + (id to accepted),
            pending = state.pending + pending,
        )
        save(state)
        return SteerSubmission.Queued(id, target, aliases, active = false) to null
    }

    private fun claimPendingLocked(sessionId: String): DeliveredSteer? {
        val index = state.pending.indexOfFirst { pending -> sessionId in pending.aliases }
        if (index < 0) return null
        val claimed = state.pending[index]
        val remaining = state.pending.toMutableList().apply { removeAt(index) }
        val updatedAccepted = state.accepted.toMutableMap()
        val existing = updatedAccepted[claimed.id]
        if (existing != null) updatedAccepted[claimed.id] = existing.copy(delivered = true)
        state = state.copy(accepted = updatedAccepted, pending = remaining)
        save(state)
        return DeliveredSteer(claimed.id, claimed.text)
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
