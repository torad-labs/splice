package splice.sessions.peer.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import splice.core.auth.BearerScheme
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.CodexNames
import splice.sessions.peer.codex.CodexRequest
import splice.sessions.peer.codex.NativeProcess
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

private const val PEERS_DIR = "peers"
internal const val PEER_JSON = "peer.json"
private const val PEER_KEY = "peer.key"
internal const val WEBHOOK_SECRET = "webhook.secret"
private const val WEBHOOK_BEARER = "webhook.bearer"
internal const val FIRST_KEY_ID = "k1"

/** Whether the reason a peer was chosen for a revoke holds in [now], the store's snapshot as the revoke commits. */
public fun interface RevokeReason {
    public operator fun invoke(now: PeerSnapshot): Boolean
}

/**
 * The peers a user registered, under `<settings dir>/peers/<name>/` (spec 2 and 2.1): peer.json, the one copy of each
 * peer key, the webhook secret and bearer, the map from a key's sha256 to its peer that the PEER door admits by, the
 * names and the reserved list, and the send-scope check.
 *
 * Nothing is created until the first [register]: a missing `peers/` reads as an empty store. The daemon holds only
 * each key's sha256; the key is written to peer.key and dropped. All published maps live inside one immutable
 * [PeerSnapshot] replaced atomically, so readers never observe a torn cross-map state. Boot verifies each peer's
 * external `peer.key` against `peer.json` and rejects inconsistent, rotating, or revoked peers without crashing
 * unrelated valid peers.
 */
public class PeerStore(
    settingsDir: Path,
    random: SecureRandom = SecureRandom(),
    private val clock: Clock = Clock.systemUTC(),
    /** `[daemon] reserved_peer_names`: names no peer may register, on top of the built-in ones. */
    reservedNames: Set<String> = emptySet(),
) {
    private val keys = PeerKeys(random)
    internal val folder: PeerFolder = PeerFolder(settingsDir.resolve(PEERS_DIR), keys)
    private val lifecycle = PeerLifecycleIo(folder, keys)
    public val ownedKeys: PeerOwnedKeys = PeerOwnedKeys(folder, keys)
    public val inboxRouting: PeerInboxRouting = PeerInboxRouting(this)
    private val rules = PeerRules(reservedNames)
    private val codexPeers = CodexPeers()
    private val reregister = PeerRegisterAgain()
    private val mutation = Mutex()

    public val root: Path get() = folder.root

    /** Why `peers/` could not be read at boot, or null. The store then admits no peer key until a register. */
    public val loadFailure: String? get() = folder.loadFailure

    /** Single immutable generation holding every map this store serves; replaced atomically on every transition. */
    @Volatile
    public var snapshot: PeerSnapshot = lifecycle.boot(folder.load(), codexPeers)
        private set

    /** When each codex peer last attached since this store loaded: a thread's end before it does not revoke it. */
    private val attachedAt = ConcurrentHashMap<String, Long>()

    /** Every registered peer, by name. */
    public fun list(): List<PeerConfig> = snapshot.peers.values.sortedBy { it.name }

    public fun get(name: String): PeerConfig? = snapshot.peers[name]

    /** Returns the active peer configuration only when [principal] matches its current registration generation. */
    public fun get(principal: PeerPrincipal): PeerConfig? = snapshot.resolve(principal)

    /** `<settings dir>/peers/<name>/`, whether or not it exists. */
    public fun dir(name: String): Path = folder.dir(name)

    public fun keyFile(name: String): Path = folder.keyFile(name)

    /** Whether [name] matches the name pattern, or is a codex peer's; a path segment from a request is checked with
     *  this before use. */
    public fun wellFormed(name: String): Boolean = rules.wellFormed(name) || codexPeers.isPeer(name)

    /** The thread each codex peer stands for, by the peer's name. */
    public val codexThreads: Map<String, CodexBinding> get() = snapshot.codexes

    /** A registered native owner, never the detached helper's own identity. Legacy peers have no inferred owner. */
    public val nativeOwners: Map<String, NativeProcess> get() = snapshot.nativeOwners

    /** Registered peers whose owner process serves its own inbound UDS socket. */
    public val nativeInboxes: Set<String> get() = snapshot.nativeInboxes

    /** The configured harness, when this peer was registered by a launch. */
    public val harnesses: Map<String, String> get() = snapshot.harnesses

    /** Optional readable display name and seatd seat name per registered peer. */
    public val labels: Map<String, PeerLabel> get() = snapshot.labels

    /**
     * Registers [request]'s thread as the codex peer `codex-<thread>`, or brings the one there up to date: peer.key
     * and peer.json for a new one, peer.json alone for a changed one, and nothing when nothing changed.
     */
    public suspend fun attachCodex(request: CodexRequest): CodexAttach = mutation.withLock {
        val snap = snapshot
        val name = codexPeers.name(request, snap.codexes)
        val active = name in snap.peers
        val existing = if (active) lifecycle.readActive(name) else null
        val refusal = lifecycle.codexRefusal(name, wellFormed(name), active, existing != null)
        if (refusal != null) return@withLock refusal
        val key = keys.mint()
        val now = clock.millis()
        val fresh = PeerFileKey(FIRST_KEY_ID, keys.hash(key), rotatedAt = now)
        val plan = codexPeers.plan(request, existing, snap.codexes, fresh)
        val (nextSnap, outcome) = lifecycle.applyCodexPlan(snap, name, plan, key, codexPeers)
        if (nextSnap != null) snapshot = nextSnap
        if (outcome is CodexAttach.Attached) attachedAt[name] = now
        outcome
    }

    /**
     * The peer whose key is the bearer in [authorization], or null. The bearer is hashed first and the hash looked
     * up, so the time the lookup takes says nothing about the key.
     */
    public fun principal(authorization: String?): PeerPrincipal? {
        val bearer = BearerScheme.bearerToken(authorization)?.takeIf { it.startsWith(KEY_PREFIX) } ?: return null
        return snapshot.byKeyHash[keys.hash(bearer)]
    }

    /** Makes [change] to a file of [name]'s that peer.json does not hold, while no register, rotate or revoke is under
     *  way. False, and nothing done, when there is no such peer. */
    internal suspend fun changing(name: String, change: PeerFileChange): Boolean = mutation.withLock {
        val registered = name in snapshot.peers
        if (registered) change.make()
        registered
    }

    /** Whether [config]'s send scope admits a resolved target, by its name, session id, or seat aliases (spec 10). */
    public fun mayReach(
        config: PeerConfig,
        targetName: String?,
        targetSessionId: String?,
        targetAliases: Collection<String> = emptyList(),
    ): Boolean =
        ANY_TARGET in config.sendTo ||
            (targetName != null && targetName in config.sendTo) ||
            (targetSessionId != null && targetSessionId in config.sendTo) ||
            targetAliases.any { it in config.sendTo }

    /**
     * Registers [request]'s peer: peer.key, then peer.json. [liveNames] are the names running registry records carry
     * now, which a new peer may not take (2.1). A register that repeats one already there answers that peer (Oct 28,
     * 2026): see [PeerRegisterAgain].
     */
    public suspend fun register(request: PeerRequest, liveNames: Set<String>): PeerRegistration =
        mutation.withLock {
            val snap = snapshot
            val handNamed = snap.peers.keys.filterNot { codexPeers.isPeer(it) || it in snap.codexes }.toSet()
            rules.malformed(request)?.let { return@withLock it }
            val existing = if (request.name in handNamed) lifecycle.readActive(request.name) else null
            if (existing != null) {
                return@withLock when (val again = reregister.decide(existing, request)) {
                    is RegisterAgain.Refused -> again.answer
                    is RegisterAgain.Keep -> {
                        val committed = lifecycle.commitExisting(snap, again, codexPeers)
                        snapshot = committed
                        val (labeled, answer) = lifecycle.updateLabel(
                            committed,
                            again.file,
                            request.label,
                            again.outcome,
                            codexPeers,
                        )
                        snapshot = labeled
                        answer
                    }
                }
            }
            rules.taken(request, liveNames, handNamed, folder)?.let { return@withLock it }
            val key = keys.mint()
            val file = lifecycle.newPeerFile(request, keys.hash(key), clock.millis())
            val label = folder.create(file, key, request.label)
            val config = folder.config(file)
            snapshot = snap.withPeer(file, config, codexPeers.binding(file), label)
            PeerRegistration.Registered(config, folder.keyFile(request.name))
        }

    /**
     * Revokes [name]: removes it from [snapshot] immediately so its key and routing fail before disk I/O runs,
     * durably tombstones `peer.json` as `REVOKED` with an empty hash so a failed delete can never resurrect the old
     * key across restart, then deletes `<settings dir>/peers/<name>/`. An unconditional revoke also cleans up a
     * leftover inactive peer directory from an earlier failed delete or rotation.
     *
     * [stillApplies] is asked under the store's lock, with the snapshot as it is then: a caller that chose [name] from
     * an earlier look repeats its reason here, so a peer registered or attached since then stays.
     */
    public suspend fun revoke(
        name: String,
        threadEndedAt: Long? = null,
        expectedOwner: NativeProcess? = null,
        stillApplies: RevokeReason? = null,
    ): Boolean = mutation.withLock {
        val snap = snapshot
        val active = name in snap.peers
        val allowed = if (active) {
            lifecycle.canRevoke(snap, name, attachedAt[name] ?: 0L, threadEndedAt, expectedOwner) &&
                stillApplies?.invoke(snap) != false
        } else {
            stillApplies == null && lifecycle.hasLeftover(name, wellFormed(name), threadEndedAt, expectedOwner)
        }
        if (!allowed) return@withLock false
        val current = if (active) folder.read(name) else null
        if (active) snapshot = snap.withoutPeer(name)
        attachedAt.remove(name)
        lifecycle.revokeFiles(name, current)
        true
    }

    /**
     * Rotates [name]'s key in two durable phases: writes `ROTATING` with the new hash before touching `peer.key`
     * (dropping the old key from [snapshot] once persisted), writes the new `peer.key`, commits `ACTIVE`, and only
     * then publishes the new generation into [snapshot]. A failure after phase 1 fails closed both in memory and
     * across reload. Null when there is no such active peer.
     */
    public suspend fun rotate(name: String): Path? = mutation.withLock {
        val snap = snapshot
        val active = snap.peers[name] ?: return@withLock null
        val current = lifecycle.readActive(name)?.takeIf { it.key.sha256 == active.keySha256 }
            ?: return@withLock null
        val key = keys.mint()
        val nextKey = PeerFileKey(
            id = keys.nextId(current.key.id),
            sha256 = keys.hash(key),
            rotatedAt = clock.millis(),
        )
        val pending = current.copy(key = nextKey, keyState = PeerKeyState.ROTATING)
        folder.write(pending)
        snapshot = snap.withoutPeer(name)
        folder.writeKey(name, key)
        val committed = pending.copy(keyState = PeerKeyState.ACTIVE)
        folder.write(committed)
        snapshot = snapshot.withPeer(
            committed,
            folder.config(committed),
            codexPeers.binding(committed),
            snap.labels[name],
        )
        folder.keyFile(name)
    }

    /**
     * Sets [name]'s webhook to [url], which the caller has already checked: mints a new webhook.secret, and writes
     * [bearer] to webhook.bearer when one is given, or removes an older one. Null when there is no such peer.
     */
    public suspend fun setWebhook(name: String, url: String, bearer: String?): WebhookFiles? = mutation.withLock {
        val snap = snapshot
        if (name !in snap.peers) return@withLock null
        val current = lifecycle.readActive(name) ?: return@withLock null
        val files = folder.writeWebhook(name, keys.secret(), bearer)
        val webhook = PeerFileWebhook(
            url = url,
            enabled = true,
            secretFile = WEBHOOK_SECRET,
            bearerFile = if (bearer != null) WEBHOOK_BEARER else null,
        )
        val next = current.copy(webhook = webhook)
        folder.write(next)
        snapshot = snap.withPeer(next, folder.config(next), codexPeers.binding(next), snap.labels[name])
        files
    }

    /** Clears [name]'s webhook and deletes its secret and bearer. False when there is no such peer. */
    public suspend fun clearWebhook(name: String): Boolean = mutation.withLock {
        val snap = snapshot
        if (name !in snap.peers) return@withLock false
        val current = lifecycle.readActive(name) ?: return@withLock false
        val next = current.copy(webhook = null)
        folder.write(next)
        folder.clearWebhook(name)
        snapshot = snap.withPeer(next, folder.config(next), codexPeers.binding(next), snap.labels[name])
        true
    }

    /** Runs [work] while no peer is named [name] and none can be registered; false, with nothing run, when one is. */
    internal suspend fun whileUnregistered(name: String, work: UnregisteredWork): Boolean = mutation.withLock {
        val free = name !in snapshot.peers
        if (free) work()
        free
    }
}

/** What must not meet a registration: it runs while no peer has the name and none can take it. */
internal fun interface UnregisteredWork {
    operator fun invoke()
}

/** The files under `peers/`: each peer's folder, its peer.json, its key and its webhook files. */
internal class PeerFolder(val root: Path, private val keys: PeerKeys) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val rules = PeerRules()
    private val codexNames = CodexNames()

    internal var ioGuard: PeerIoGuard? = null

    /** Why [load] could not list `peers/`, or null. */
    var loadFailure: String? = null
        private set

    fun dir(name: String): Path = root.resolve(name)

    fun keyFile(name: String): Path = dir(name).resolve(PEER_KEY)

    /** Writes a new peer's folder, key, optional label and peer.json. One that fails part way leaves nothing behind,
     *  so the name can be registered again and readers never observe a peer without its initial label. */
    fun create(file: PeerFile, key: String, incomingLabel: PeerLabel? = null): PeerLabel? =
        Cancellables.runCatchingCancellable {
            for (folder in listOf(root, dir(file.name))) {
                val open = SecureFile.ownerOnlyDirectory(folder)
                check(open == null) { "peer folder $folder is not owner-only: $open" }
            }
            writeKey(file.name, key)
            val label = incomingLabel?.let { saveLabel(file.name, existing = null, incoming = it) }
            write(file)
            label
        }.onFailure { failure ->
            deleteTree(dir(file.name))
            throw failure
        }.getOrThrow()

    fun writeKey(name: String, key: String) {
        val path = keyFile(name)
        ioGuard?.before(PeerIoStep.WRITE_KEY, path)
        SecureFile.writeAtomic0600(path, key + "\n")
    }

    fun write(file: PeerFile) {
        ioGuard?.before(PeerIoStep.WRITE_METADATA, dir(file.name).resolve(PEER_JSON))
        writeJson(file.name, PEER_JSON, json.encodeToString(PeerFile.serializer(), file) + "\n")
    }

    fun saveLabel(name: String, existing: PeerLabel?, incoming: PeerLabel): PeerLabel? {
        val display = incoming.displayName ?: existing?.displayName
        val seat = incoming.seat ?: existing?.seat
        val merged = PeerLabel(display, seat).takeIf { it.displayName != null || it.seat != null }
        if (merged != null && merged != existing) {
            val text = json.encodeToString(
                PeerFileLabel.serializer(),
                PeerFileLabel(merged.displayName, merged.seat),
            ) + "\n"
            ioGuard?.before(PeerIoStep.WRITE_LABEL, dir(name).resolve("label.json"))
            writeJson(name, "label.json", text)
        }
        return merged
    }

    private fun writeJson(name: String, fileName: String, text: String) {
        SecureFile.writeAtomic0600(dir(name).resolve(fileName), text)
    }

    fun readLabel(name: String): PeerLabel? {
        val path = dir(name).resolve("label.json")
        if (!Files.isRegularFile(path)) return null
        val parsed = Cancellables.runCatchingBestEffort {
            json.decodeFromString(PeerFileLabel.serializer(), Files.readString(path))
        }.onFailure { HandledFailures.record("peer_store.read_label", it) }.getOrNull() ?: return null
        return PeerLabel(parsed.displayName, parsed.seat).takeIf { it.displayName != null || it.seat != null }
    }

    /** Writes webhook.secret and, when given, webhook.bearer; an older bearer is removed when none is given. */
    fun writeWebhook(name: String, secret: String, bearer: String?): WebhookFiles {
        val secretFile = dir(name).resolve(WEBHOOK_SECRET)
        val bearerFile = dir(name).resolve(WEBHOOK_BEARER)
        SecureFile.writeAtomic0600(secretFile, secret + "\n")
        if (bearer != null) {
            SecureFile.writeAtomic0600(bearerFile, bearer.trim() + "\n")
        } else {
            Files.deleteIfExists(bearerFile)
        }
        return WebhookFiles(secretFile, bearer != null)
    }

    fun clearWebhook(name: String) {
        Files.deleteIfExists(dir(name).resolve(WEBHOOK_SECRET))
        Files.deleteIfExists(dir(name).resolve(WEBHOOK_BEARER))
    }

    /** [name]'s peer.json, or null when there is none or this splice cannot use it, which is recorded with why. One of
     *  another version is left alone even where its fields read as today's: writing it back would lose what it adds. */
    fun read(name: String): PeerFile? {
        val path = dir(name).resolve(PEER_JSON)
        if (!Files.isRegularFile(path)) return null
        return Cancellables.runCatchingBestEffort {
            val file = json.decodeFromString(PeerFile.serializer(), Files.readString(path))
            check(file.v == PEER_FILE_VERSION) {
                "peer '$name' has a peer.json of version ${file.v}, and this splice reads version $PEER_FILE_VERSION"
            }
            file
        }.onFailure { HandledFailures.record("peer_store.read", it) }.getOrNull()?.takeIf { it.name == name }
    }

    /** Every active peer.json whose external `peer.key` matches its stored hash; inconsistent entries fail closed
     *  individually without crashing unrelated valid peers. */
    fun load(): List<BootedPeer> {
        if (!Files.isDirectory(root)) return emptyList()
        val names = Cancellables.runCatchingBestEffort {
            Files.list(root).use { stream -> stream.map { it.fileName.toString() }.toList() }
        }.onFailure { loadFailure = "$root: ${SafeFailureText.render(it)}" }.getOrNull().orEmpty()
        return names.filter { rules.wellFormed(it) || codexNames.isPeer(it) }.sorted().mapNotNull { name ->
            read(name)?.let { file -> PeerLifecycleIo(this, keys).verify(name, file) }
        }
    }

    fun config(file: PeerFile): PeerConfig = PeerConfig(
        name = file.name,
        sessionId = file.sessionId,
        createdAt = file.createdAt,
        cwd = file.cwd,
        key = PeerKeyRef(id = file.key.id, sha256 = file.key.sha256),
        sendTo = file.scope.sendTo,
        webhook = file.webhook?.let { PeerWebhook(it.url, it.enabled, it.secretFile, it.bearerFile) },
    )

    fun deleteTree(dir: Path) {
        if (!Files.exists(dir)) return
        ioGuard?.before(PeerIoStep.DELETE_TREE, dir)
        val paths = Files.walk(dir).use { stream -> stream.sorted(Comparator.reverseOrder()).toList() }
        paths.forEach { Files.deleteIfExists(it) }
    }
}
