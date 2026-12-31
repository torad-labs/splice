package splice.desktop.steer

import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal data class SteerKey(
    val id: String,
    val target: String,
    val digest: String,
    val session: String? = null,
    val peer: Boolean = false,
) {
    fun matches(entry: AcceptedSteer): Boolean {
        if (target != entry.target || digest != entry.digest) return false
        if (entry.peer != null && peer != entry.peer) return false
        // Before explicit session fields, gateway records had an owner and native v2 had a ticket
        // and exactly the signed pair of aliases. Never infer a binding from today's chat files.
        val bound = entry.session ?: entry.owner
        if (bound == null && entry.ticket != null) {
            return session != null && entry.aliases.toSet() == setOf(target, session)
        }
        return session == bound
    }
}

/** One lock for the two existing on-disk representations. No delivery, listener or provider lookup
 * runs in this critical section. A standalone mailbox has no Project queue to contend with. */
internal class SteerJournal(private val file: Path, projectDirectory: Path?) {
    val projects = projectDirectory?.let(::ProjectJournal)

    private inline fun <T> locked(block: () -> T): T {
        if (projects != null) return projects.locked(block)
        Files.createDirectories(file.toAbsolutePath().parent)
        return TopologyFileLock.held(file, block)
    }

    fun entries(): Map<String, AcceptedSteer> = locked { read() }

    /** Called by ProjectInbox only within ProjectJournal.edit. */
    fun containsLocked(id: String): Boolean = id in read()

    /** Pre-upgrade clients could leave one ID in both files. Keep it out of every wake and poll. */
    fun dispatchableLocked(rows: List<PendingMessage>): List<PendingMessage> {
        if (rows.isEmpty()) return rows
        val existing = read()
        return rows.filterNot { it.message.id in existing }
    }

    /** Null means free for preflight, or durably claimed when a candidate was supplied. */
    inline fun admit(
        key: SteerKey,
        candidate: AcceptedSteer?,
        resolve: (AcceptedSteer) -> SteerDelivery,
    ): SteerSubmission? {
        val existing = locked {
            val rows = read()
            val prior = rows[key.id]
            if (prior == null && projects?.claimedLocked(key.id) == true) return@locked null
            if (prior == null && candidate != null) save(rows + (key.id to candidate))
            rows
        } ?: return SteerSubmission.IdConflict(key.id)
        val prior = existing[key.id] ?: return null
        if (!key.matches(prior)) return SteerSubmission.IdConflict(key.id)
        return SteerSubmission.Duplicate(key.id, key.target, resolve(prior), prior.owner != null)
    }

    inline fun complete(
        id: String,
        delivery: SteerDelivery,
        owner: String?,
        input: SteerInput,
        now: Long,
        changed: (String) -> Unit = {},
    ): Boolean {
        var updated: String? = null
        val found = locked {
            val rows = read()
            val original = input.original(id, rows) ?: return@locked false
            val prior = rows[original] ?: return@locked false
            if (prior.owner != owner || prior.ticket != id.takeUnless { it == original }) return@locked false
            val late = delivery == SteerDelivery.ENTERED && prior.delivery == SteerDelivery.UNKNOWN.wire
            if (prior.delivery == SteerDelivery.HANDED.wire || late) {
                save(rows + (original to prior.copy(delivery = delivery.wire, updatedAtMs = now)))
                updated = original
            }
            true
        }
        if (updated != null) changed(requireNotNull(updated))
        return found
    }

    private fun read(): Map<String, AcceptedSteer> {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyMap()
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IOException("Invalid Desktop steering record")
        val state = decode()
        if (state.version !in 1..STEER_STATE_VERSION || state.accepted.any { (id, row) -> id != row.id }) {
            throw IOException("Inconsistent Desktop steering record")
        }
        return state.accepted
    }

    private fun decode(): SteerStateFile = try {
        SpliceJson.ignoreUnknown.decodeFromString(SteerStateFile.serializer(), Files.readString(file))
    } catch (failure: IllegalArgumentException) {
        HandledFailures.recordTypeOnly("desktop.steer.load_parse", failure)
        throw IOException("Unreadable Desktop steering record", failure)
    }

    private fun save(rows: Map<String, AcceptedSteer>) {
        val json = SpliceJson.pretty.encodeToString(SteerStateFile.serializer(), SteerStateFile(accepted = rows))
        SecureFile.writeAtomic0600(file, json + "\n")
        FileChannel.open(file.toAbsolutePath().parent, StandardOpenOption.READ).use { it.force(true) }
    }
}
