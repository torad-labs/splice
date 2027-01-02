// NEW: server mode (docs/specs/server-mode.md, F1, F2 and decision 4). The keys a server answers: each bound to one
// person, minted by the operator or by a sign-in, listed without its secret, and revoked one at a time or for a
// whole person on their last day. A key a sign-in minted is bound to the device that signed in too: a newer sign-in
// on that device leaves the older key working until the newer one is first used, so a session still holding the
// older key is never cut off mid-turn, and the older key is then superseded; another device's keys are never touched.
// The daemon holds each key's hash and nothing else; a revoke replaces the map the listener reads before it returns, so the key fails on the very next request. When a key was last used is kept in
// memory as it happens and written with the next change, or once a minute, so a turn never waits on the disk.
package splice.server.profile

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.Serializable
import splice.core.topology.DEFAULT_SERVER_KEY_PREFIX
import splice.server.caller.DelegatedKeys
import splice.server.caller.DelegationDenial
import splice.server.caller.DelegationVerdict
import splice.server.keys.KeyIdentity
import splice.server.keys.KeyImport
import splice.server.keys.KeyLifecycle
import splice.server.keys.KeyMint
import splice.server.keys.KeyRevocation
import splice.server.keys.KeyRevocations
import splice.server.keys.KeyState
import splice.server.keys.KeyStatusLookup
import splice.server.keys.KeyUses
import splice.server.keys.KeyWriter
import splice.server.keys.ServerKeyCodec
import splice.server.keys.ServiceGrant
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock

/** One key as the server keeps and lists it: its [hash], never the key. Times are epoch milliseconds. */
@Serializable(with = ServerKeyCodec::class)
public data class ServerKey(val identity: KeyIdentity, val lifecycle: KeyLifecycle) {
    public val prefix: String get() = identity.prefix
    public val hash: String get() = identity.hash
    public val person: String get() = identity.person
    public val name: String? get() = identity.name
    public val source: String get() = identity.source
    public val device: String? get() = identity.device
    public val createdAt: Long get() = lifecycle.createdAt
    public val expiresAt: Long? get() = lifecycle.expiresAt
    public val lastUsedAt: Long? get() = lifecycle.lastUsedAt
    public val revokedAt: Long? get() = lifecycle.revokedAt
    public val supersededBy: String? get() = lifecycle.supersededBy
    public val generation: Long? get() = lifecycle.generation
    public val service: ServiceGrant? get() = lifecycle.service

    internal val ordinary: Boolean get() = source != BROWSER_SOURCE && service == null

    /** Whether this key names one of its owner's own machines (DEVICE_SOURCE): it may use every provider this gateway
     *  serves, the ones `[server] commands` leaves out for members included. */
    public val ownersDevice: Boolean get() = source == DEVICE_SOURCE

    internal fun numbered(generation: Long): ServerKey = copy(lifecycle = lifecycle.copy(generation = generation))

    internal fun used(now: Long): ServerKey = copy(lifecycle = lifecycle.copy(lastUsedAt = now))

    internal fun revoked(now: Long, replacement: String? = supersededBy): ServerKey =
        copy(lifecycle = lifecycle.copy(revokedAt = now, supersededBy = replacement))

    /** Why this key is refused at [nowMs]: revoked, or expired by then; null while it admits. The one rule the
     *  listener admits by (ServerKeys.admit) and the metrics list a person by (ServerKeys.livePeople, F6). */
    public fun refusalAt(nowMs: Long): KeyVerdict? = when {
        revokedAt != null -> KeyVerdict.Revoked(this)
        lifecycle.expiresAt?.let { nowMs >= it } == true -> KeyVerdict.Expired(this)
        else -> null
    }

    /** A browser session that expired without being revoked at [nowMs]: it opens nothing, and nothing need remember
     *  it. A revoked one is kept, so its revocation is never forgotten. */
    internal fun lapsedSession(nowMs: Long): Boolean =
        source == BROWSER_SOURCE && revokedAt == null && refusalAt(nowMs) != null
}

/** What a mint asks for: the [person] (a canonical owner ID), a [name] for the key, how long it lives, and for a key a
 *  sign-in mints, the [device] it is for. */
public data class KeyRequest(
    val person: String,
    val name: String? = null,
    val lifetimeMs: Long? = null,
    val source: String = OPERATOR_SOURCE,
    val device: String? = null,
    val service: ServiceGrant? = null,
) {
    init {
        require(service == null || source == OPERATOR_SOURCE) { "only an operator can issue a service key" }
        require(source != DEVICE_SOURCE || device != null) { "a device key names its device" }
    }
}

/** A key just minted, and [row], what the server keeps of it. The key is held out of sight, so nothing that prints or
 *  logs this object shows it: only [reveal] gives it, for the one answer that shows it to its person. */
public class MintedKey(private val key: String, public val row: ServerKey) {
    public fun reveal(): String = key
}

internal sealed class KeyIssue {
    data class Created(val key: MintedKey) : KeyIssue()
    data class Held(val row: ServerKey) : KeyIssue()
}

/** What presenting a key came to. */
public sealed class KeyVerdict {
    public data class Admitted(val key: ServerKey) : KeyVerdict()

    /** No key was sent, or not one this server issued. */
    public data object Unknown : KeyVerdict()

    public data class Revoked(val key: ServerKey) : KeyVerdict()

    public data class Expired(val key: ServerKey) : KeyVerdict()
}

/** Management may distinguish a non-inference credential from an unknown one, but never admit it. */
internal fun interface NonOrdinaryKeyLookup {
    operator fun invoke(presented: String): ServerKey?
}

public class ServerKeys(
    /** `<state>/server/keys.json`. Read here, once; a file that is there and cannot be read throws. */
    file: Path,
    /** The file is written here, never on the thread a request arrived on. */
    io: CoroutineDispatcher,
    private val clock: Clock = Clock.systemUTC(),
    random: SecureRandom = SecureRandom(),
    keyPrefix: String = DEFAULT_SERVER_KEY_PREFIX,
) {
    private val writer = KeyWriter(file, io)
    private val mint = KeyMint(random, keyPrefix)

    @Volatile
    private var snapshot: KeyState = writer.read()

    private val byHash: Map<String, ServerKey> get() = snapshot.byHash
    private val uses = KeyUses(clock)
    internal val revocations = KeyRevocations()

    /** Minimal view for a canonical owner; neither verifying nor listing status counts as key use. */
    internal val status = KeyStatusLookup { person -> snapshot.status(person, clock.millis()) }

    /** Inference deliberately reports browser and service keys as Unknown. */
    internal val nonOrdinary = NonOrdinaryKeyLookup { presented ->
        val hash = mint.presentedHash(presented)
        if (writer.sealed || hash == null) null else byHash[hash]?.takeUnless(ServerKey::ordinary)
    }

    /** Live actor and target eligibility are read from the same committed snapshot. Refusals consume nothing. */
    internal val delegation = DelegatedKeys { presented, targets ->
        val hash = mint.presentedHash(presented)
        if (writer.sealed || hash == null) {
            DelegationVerdict.Refused(DelegationDenial.NoKey)
        } else {
            val now = clock.millis()
            snapshot.delegation(hash, targets, now).also { result ->
                if (result is DelegationVerdict.Granted) uses.record(result.principal.actor, now)
            }
        }
    }

    /** Every key, oldest first, or only [person]'s: each with when it was last used, none with a secret. */
    public fun list(person: String? = null): List<ServerKey> = byHash.values
        .filter { person == null || it.person == person }
        .map(uses::merged)
        .sortedWith(compareBy({ it.createdAt }, { it.prefix }))

    /** Everyone who holds a key the listener would admit now: by the same rule admit() refuses one by. */
    public fun livePeople(): Set<String> {
        val now = clock.millis()
        return byHash.values.filter { it.ordinary && it.refusalAt(now) == null }
            .mapTo(sortedSetOf()) { it.person }
    }

    /** Every device that holds a device key the listener would admit now, by the name on its key. */
    public fun liveDevices(): Set<String> {
        val now = clock.millis()
        return byHash.values.filter { it.ownersDevice && it.refusalAt(now) == null }
            .mapNotNullTo(sortedSetOf()) { it.device }
    }

    /** Mints a key for [request]. Browser sessions that have expired unrevoked are dropped as it does: each sign-in
     *  adds one, and an expired one opens nothing, so the file and the admin list stay one row per live session. A
     *  revoked row and every other source's row are kept, so no revocation is ever forgotten. */
    public suspend fun mint(request: KeyRequest): MintedKey = writer {
        require(request.source != DEVICE_SOURCE) { "Device keys use issue to handle name conflicts" }
        create(request, clock.millis())
    }

    internal suspend fun issue(request: KeyRequest): KeyIssue = writer {
        val now = clock.millis()
        // Check and publish on the same writer lane. Concurrent requests must see the first live key.
        if (request.source == DEVICE_SOURCE) {
            val held = byHash.values.firstOrNull {
                val sameDevice = it.ownersDevice && it.person == request.person && it.device == request.device
                sameDevice && it.refusalAt(now) == null
            }
            if (held != null) return@writer KeyIssue.Held(held)
        }
        KeyIssue.Created(create(request, now))
    }

    private fun create(request: KeyRequest, now: Long): MintedKey {
        val kept = byHash.filterValues { !it.lapsedSession(now) }
        val prefix = mint.prefix(kept.values.mapTo(HashSet()) { it.prefix })
        val key = mint.key(prefix)
        val row = ServerKey(
            KeyIdentity(prefix, mint.hash(key), request.person, request.name, request.source, request.device),
            KeyLifecycle(
                createdAt = now,
                expiresAt = request.lifetimeMs?.let { now + it },
                generation = snapshot.nextGeneration.takeUnless { request.source == BROWSER_SOURCE },
                service = request.service?.forStore(),
            ),
        )
        publish(kept + (row.hash to row))
        return MintedKey(key, row)
    }

    /** Imports a hash once. Conflicts include revoked and expired rows, which a repeat import must not revive. */
    internal suspend fun importKey(asked: KeyImport): ServerKey? = writer {
        val key = asked.row(clock.millis()).numbered(snapshot.nextGeneration)
        if (held(key)) return@writer null
        publish(byHash + (key.hash to key))
        key
    }

    /** Whether this worker has retired and keeps no new key. */
    internal val retired: Boolean get() = writer.sealed

    /** Whether [asked]'s hash or prefix is held already, so that importing it now would be refused. */
    internal fun holds(asked: KeyImport): Boolean = held(asked.row(clock.millis()))

    private fun held(key: ServerKey): Boolean = key.hash in byHash || byHash.values.any { it.prefix == key.prefix }

    /** A signed browser cookie only refers to a dashboard session, never to an inference key. */
    internal fun browserSession(reference: String): ServerKey? =
        byHash[reference]?.takeUnless { writer.sealed }
            ?.takeIf { it.source == BROWSER_SOURCE && it.refusalAt(clock.millis()) == null }

    /** Revokes the key [prefix] names and answers it, as it now stands; null when no key has that prefix. A key
     *  already revoked keeps the moment it was first revoked. */
    public suspend fun revoke(prefix: String): ServerKey? = writer {
        val key = byHash.values.firstOrNull { it.prefix == prefix } ?: return@writer null
        if (key.revokedAt != null) return@writer uses.merged(key)
        val now = clock.millis()
        val revoked = key.revoked(now)
        publish(byHash + (revoked.hash to revoked), KeyRevocation(key.person, now))
        uses.merged(revoked)
    }

    /** Offboards [person], revoking every row not already revoked, including dashboard sessions. */
    public suspend fun revokePerson(person: String): Int = writer {
        val now = clock.millis()
        val affected = byHash.filterValues { it.person == person && it.revokedAt == null }
        if (affected.isNotEmpty()) {
            val revoked = affected.mapValues { (_, key) -> key.revoked(now) }
            publish(byHash + revoked, KeyRevocation(person, now))
        }
        affected.size
    }

    /** Verifies an inference key against committed state, without recording use or rotating any other key. */
    public fun verify(presented: String?): KeyVerdict {
        if (writer.sealed) return KeyVerdict.Unknown
        val hash = mint.presentedHash(presented) ?: return KeyVerdict.Unknown
        return snapshot.verdict(hash, clock.millis())
    }

    /** A verified key is used here. A sign-in key's first use durably revokes older keys of that device. */
    public suspend fun admit(presented: String?): KeyVerdict {
        val verdict = verify(presented)
        val key = (verdict as? KeyVerdict.Admitted)?.key ?: return verdict
        if (uses.rotationPending(key)) return useSignIn(key.hash)
        uses.record(key, clock.millis())
        return verdict
    }

    private suspend fun useSignIn(hash: String): KeyVerdict = writer {
        if (writer.sealed) return@writer KeyVerdict.Unknown
        val now = clock.millis()
        val verdict = snapshot.verdict(hash, now)
        val key = (verdict as? KeyVerdict.Admitted)?.key ?: return@writer verdict
        val rotated = if (uses.first(key)) snapshot.rotated(key, now) else null
        if (rotated != null) {
            publish(rotated, KeyRevocation(key.person, now))
        } else {
            uses.record(key, now)
        }
        verdict
    }

    /** Whether [text] holds a key this server issued, live or not, anywhere in it. What a caller sends beside the key
     *  that admitted it is asked this before any of it leaves the machine: a person's key stays at the server. Each
     *  run with a key's shape is hashed and looked up, as [admit] does, so secrets of any admitted length match by
     *  hash, benign text sharing only a public prefix is never flagged, and nothing is marked used. */
    internal fun heldIn(text: String): Boolean = snapshot.heldIn(text, mint)

    /** Writes when each key was last used, if any was used since the last write and that write is [olderThanMs] old.
     *  The listener asks after a turn; the daemon's stop asks with 0, so nothing is lost at a restart. */
    public suspend fun keepUse(olderThanMs: Long = USE_KEPT_EVERY_MS) {
        if (!uses.pending(clock.millis(), olderThanMs)) return
        writer {
            if (!writer.sealed && uses.pending(clock.millis(), olderThanMs)) publish(byHash)
        }
    }

    /** Finish old writes before releasing the process's exclusive state ownership; reject any later write here. */
    internal suspend fun sealForHandover() = writer {
        if (writer.sealed) return@writer
        if (uses.pending(clock.millis(), age = 0)) publish(byHash)
        writer.seal()
        revocations.shutdown()
    }

    /** Only the writer's lane can commit. A failed write changes neither the visible state nor the event feed. */
    private fun publish(keys: Map<String, ServerKey>, change: KeyRevocation? = null) {
        val version = uses.observed()
        val kept = keys.mapValues { (_, key) -> uses.merged(key) }
        val next = KeyState(kept)
        writer.write(kept.values)
        snapshot = next
        uses.committed(version, clock.millis())
        change?.let(revocations::published)
    }
}

/** The source of a key the operator issued, from the CLI, the control plane or an admin's key. */
internal const val OPERATOR_SOURCE: String = "operator"

/** The source of a key a person's own sign-in minted (F2). */
internal const val SIGNIN_SOURCE: String = "signin"

internal const val BROWSER_SOURCE: String = "browser"

internal const val IMPORT_SOURCE: String = "import"

/** The source of a key the owner issued, on the gateway's own machine, for another machine of theirs. */
internal const val DEVICE_SOURCE: String = "device"

// why: an operator reads "last used" to find the keys nobody uses, in days; a minute of it lost to a crash changes
// no such answer, and one write a minute is nothing to the disk.
private const val USE_KEPT_EVERY_MS = 60_000L
