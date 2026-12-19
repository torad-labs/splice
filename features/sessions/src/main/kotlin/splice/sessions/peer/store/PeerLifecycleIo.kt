package splice.sessions.peer.store

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.sessions.peer.PeerLabel
import splice.sessions.peer.codex.NativeProcess
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Durable storage step passed to [PeerIoGuard] before mutating files under `peers/`. */
internal enum class PeerIoStep { WRITE_METADATA, WRITE_KEY, WRITE_LABEL, DELETE_TREE }

/** Optional fault-injection seam on [PeerFolder] for tests exercising mid-write and delete failures. */
internal fun interface PeerIoGuard {
    fun before(step: PeerIoStep, path: Path)
}

/** A peer whose `peer.json`, active `generation`/`keyState`, and external `peer.key` all matched at boot. */
internal data class BootedPeer(val file: PeerFile, val label: PeerLabel?)

/** Boot verification, attach/revoke guards, and durable tombstone+delete helpers for [PeerStore]. */
internal class PeerLifecycleIo(private val folder: PeerFolder, private val keys: PeerKeys) {
    fun boot(entries: List<BootedPeer>, codexPeers: CodexPeers): PeerSnapshot {
        val counts = entries.groupingBy { it.file.key.sha256 }.eachCount()
        return entries.fold(PeerSnapshot()) { acc, entry ->
            val hash = entry.file.key.sha256
            if ((counts[hash] ?: 0) > 1) {
                HandledFailures.record(
                    "peer_store.load_duplicate_key",
                    IllegalStateException("peer '${entry.file.name}' shares a key hash with another peer"),
                )
                acc
            } else {
                acc.withPeer(entry.file, folder.config(entry.file), codexPeers.binding(entry.file), entry.label)
            }
        }
    }

    fun commitExisting(snap: PeerSnapshot, again: RegisterAgain.Keep, codexPeers: CodexPeers): PeerSnapshot {
        if (again.outcome != RegisterOutcome.UPDATED) return snap
        folder.write(again.file)
        val label = snap.labels[again.file.name]
        return snap.withPeer(again.file, folder.config(again.file), codexPeers.binding(again.file), label)
    }

    fun updateLabel(
        snap: PeerSnapshot,
        file: PeerFile,
        incoming: PeerLabel,
        baseOutcome: RegisterOutcome,
        codexPeers: CodexPeers,
    ): Pair<PeerSnapshot, PeerRegistration.Registered> {
        val existingLabel = snap.labels[file.name]
        val merged = folder.saveLabel(file.name, existingLabel, incoming)
        val changed = merged != existingLabel
        val config = folder.config(file)
        val next = if (changed) snap.withPeer(file, config, codexPeers.binding(file), merged) else snap
        val outcome = if (changed) RegisterOutcome.UPDATED else baseOutcome
        return next to PeerRegistration.Registered(config, folder.keyFile(file.name), outcome)
    }

    fun newPeerFile(request: PeerRequest, keyHash: String, now: Long): PeerFile = PeerFile(
        name = request.name,
        sessionId = UUID.randomUUID().toString(),
        createdAt = now,
        cwd = request.cwd,
        key = PeerFileKey(FIRST_KEY_ID, keyHash, rotatedAt = now),
        scope = PeerFileScope(request.sendTo),
        owner = request.owner?.let { PeerFileOwner(it.pid, it.procStart, it.pidDomain) },
        nativeInbox = request.nativeInbox,
        harness = request.harness,
    )

    fun readActive(name: String): PeerFile? =
        folder.read(name)?.takeIf { it.keyState == PeerKeyState.ACTIVE && it.generation >= 1L }

    fun codexRefusal(name: String, wellFormed: Boolean, active: Boolean, readable: Boolean): CodexAttach.Refused? =
        when {
            !wellFormed -> CodexAttach.Refused(PeerRefusal.INVALID, "invalid peer name")
            active && !readable -> CodexAttach.Refused(PeerRefusal.TAKEN, "a peer named '$name' already exists")
            !active && Files.exists(folder.dir(name)) ->
                CodexAttach.Refused(PeerRefusal.TAKEN, "a peer named '$name' already exists")
            else -> null
        }

    fun canRevoke(
        snap: PeerSnapshot,
        name: String,
        lastAttachedAt: Long,
        threadEndedAt: Long?,
        expectedOwner: NativeProcess?,
    ): Boolean {
        val ended = threadEndedAt == null || (snap.codexes[name] != null && lastAttachedAt <= threadEndedAt)
        val stillOwned = expectedOwner == null || snap.nativeOwners[name] == expectedOwner
        return ended && stillOwned
    }

    fun hasLeftover(name: String, wellFormed: Boolean, threadEndedAt: Long?, expectedOwner: NativeProcess?): Boolean {
        val unconditional = threadEndedAt == null && expectedOwner == null
        return unconditional && wellFormed && Files.exists(folder.dir(name))
    }

    fun revokeFiles(name: String, current: PeerFile?) {
        val tombstoneFailure = current?.let { file ->
            val revoked = file.copy(key = file.key.copy(sha256 = ""), keyState = PeerKeyState.REVOKED)
            Cancellables.runCatchingCancellable { folder.write(revoked) }
                .onFailure { HandledFailures.record("peer_store.revoke_tombstone", it) }
                .exceptionOrNull()
        }
        val deleteFailure = Cancellables.runCatchingCancellable { folder.deleteTree(folder.dir(name)) }
            .onFailure { HandledFailures.record("peer_store.revoke_delete", it) }
            .exceptionOrNull()
        if (deleteFailure != null) {
            if (tombstoneFailure != null) deleteFailure.addSuppressed(tombstoneFailure)
            throw deleteFailure
        }
    }

    fun applyCodexPlan(
        snap: PeerSnapshot,
        name: String,
        plan: CodexPlan,
        key: String,
        codexPeers: CodexPeers,
    ): Pair<PeerSnapshot?, CodexAttach> {
        val keyFile = folder.keyFile(name)
        return when (plan) {
            is CodexPlan.Refused -> null to CodexAttach.Refused(plan.why, plan.reason)
            is CodexPlan.Same -> {
                val config = snap.peers[name] ?: folder.config(plan.file)
                val next = if (name in snap.peers) {
                    null
                } else {
                    snap.withPeer(plan.file, config, codexPeers.binding(plan.file), snap.labels[name])
                }
                next to CodexAttach.Attached(config, keyFile, fresh = false)
            }
            is CodexPlan.Update -> {
                folder.write(plan.file)
                val config = folder.config(plan.file)
                val next = snap.withPeer(plan.file, config, codexPeers.binding(plan.file), snap.labels[name])
                next to CodexAttach.Attached(config, keyFile, fresh = true)
            }
            is CodexPlan.Create -> {
                folder.create(plan.file, key)
                val config = folder.config(plan.file)
                val next = snap.withPeer(plan.file, config, codexPeers.binding(plan.file), label = null)
                next to CodexAttach.Attached(config, keyFile, fresh = true)
            }
        }
    }

    fun verify(name: String, file: PeerFile): BootedPeer? {
        val active = file.keyState == PeerKeyState.ACTIVE && file.generation >= 1L
        if (!active) {
            HandledFailures.record(
                "peer_store.load_inactive",
                IllegalStateException("peer '$name' is ${file.keyState} (generation=${file.generation})"),
            )
            return null
        }
        val path = folder.keyFile(name)
        val key = if (Files.isRegularFile(path)) {
            Cancellables.runCatchingBestEffort { Files.readString(path).trim() }
                .onFailure { HandledFailures.record("peer_store.read_key", it) }
                .getOrNull()
        } else {
            null
        }
        return if (key != null && keys.matches(key, file.key.sha256)) {
            BootedPeer(file, folder.readLabel(name))
        } else {
            HandledFailures.record(
                "peer_store.load_key_mismatch",
                IllegalStateException("peer '$name' key file is missing or does not match peer.json"),
            )
            null
        }
    }
}
