// The structured writer behind PUT /api/topology. It edits splice.toml in place, verifies the result,
// backs the file up first and keeps the lock and write owner-only.
package splice.topology

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.model.HeadDiscoveredModels
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyWriteResult
import splice.core.topology.toml.TomlKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.io.DirectoryListing
import splice.storage.io.FilesListing
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import splice.storage.io.TopologyFileTarget
import splice.topology.toml.TomlPatch
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

// why: enough to walk a session of console edits back one by one. Each backup is a whole copy of
// splice.toml, header secrets included, so they are not kept forever; the name's UTC stamp sorts them.
private const val BACKUPS_KEPT = 10
private const val TOPOLOGY_FILE = "splice.toml"
private const val UNEXPRESSIBLE = "the writer cannot express this edit; nothing was written"
private const val CHANGED_SINCE_READ =
    "$TOPOLOGY_FILE changed while this write was prepared; nothing was written, read it again"

/** splice.toml text to the topology it declares — TopologyLoader.parse in production, the loader the
 *  daemon boots with, so the writer's verdict and the next boot's cannot differ. */
public fun interface TopologyParse {
    public operator fun invoke(text: String): Topology
}

public class TopologyWriter(
    public val path: Path,
    /** V4-284: the directory the backups go to, splice's own (StatePaths.configBackupsDir). */
    private val backups: Path,
    private val parse: TopologyParse,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    /** 2026-09-22: what each head's endpoint served at start, so an allowlist naming a discovered
     *  model validates here exactly as it resolves at boot. */
    private val discovered: HeadDiscoveredModels = HeadDiscoveredModels { emptyList() },
    private val listing: DirectoryListing = FilesListing,
) {
    private val json = Json { encodeDefaults = false }
    private val keys = TomlKeys()

    /** The topology the file declares right now, as the canonical tree the console reads and edits.
     *  Throws what the parser throws when the file does not parse; the route answers that. */
    public fun read(): Topology = parse(Files.readString(path))

    public fun current(): JsonObject = tree(read())

    /** [topology] as its canonical tree: TOML key names, defaults omitted, key quoting removed. */
    public fun tree(topology: Topology): JsonObject =
        keys.canonical(json.encodeToJsonElement(Topology.serializer(), topology)).jsonObject

    /** Write [requested], which the caller built from [basedOn]: the tree it read ([current], or [tree] of the
     *  topology it parsed). The file is patched from what it holds now to [requested], so a change that landed after
     *  the caller's read would be patched back out with nothing said; such a write is refused instead, to be read
     *  again (config audit, Nov 2026: a capture toggle and a command's setting saved together lost one of the two).
     *  The trees are compared, not the bytes, so a comment edited meanwhile neither refuses nor is lost.
     *
     *  A part of the file that is off is in neither tree. One [requested] does not name stays in the file as it is
     *  written. One it names again, such as a provider added under the name of a broken one or a setting given a
     *  new value, replaces the broken statements, which are in the backup; a second one beside them would be no file
     *  at all. */
    public fun write(requested: Topology, basedOn: JsonObject): TopologyWriteResult {
        val existing = Files.readString(path)
        val (stored, held) = Cancellables.runCatchingCancellable { parse(existing).let { it to tree(it) } }
            .getOrElse { failure ->
                val why = SafeFailureText.render(failure)
                return refused("$TOPOLOGY_FILE on disk does not parse, so it cannot be edited: $why")
            }
        val wanted = tree(requested)
        val parts = ConfigParts(existing)
        val replaced = stored.off.filter { parts.statedIn(wanted, it.part) }.map { it.part }
        val left = requested.extensions.copy(off = stored.off.filterNot { it.part in replaced })
        val asked = requested.copy(extensions = left)
        // An edit is refused for what it brings: a finding the file already carries (a head whose roster the endpoint
        // did not list at start) is not the doing of removing another command, or of changing a window.
        val findings by lazy {
            val standing = checks(stored).findings().toSet()
            checks(asked).findings().filterNot { it in standing }
        }
        return when {
            held != basedOn -> refused(CHANGED_SINCE_READ)
            stored.harnesses != requested.harnesses -> TopologyWriteResult.Refused(
                listOf(TopologyFinding("harnesses", "edit harness declarations directly in splice.toml")),
            )
            findings.isNotEmpty() -> TopologyWriteResult.Refused(findings)
            else -> land(existing, TomlPatch(parts.removed(replaced), wanted).compose(held), wanted)
        }
    }

    /** A file a setting names is looked for where a start looks for it: beside splice.toml. */
    private fun checks(topology: Topology) = TopologyChecks(
        topology,
        discovered,
        backups,
        withRosters = true,
        configDir = path.toAbsolutePath().parent,
    )

    /** splice.toml without the lines of [parts], each a setting splice does not know or has retired: they set nothing,
     *  so nothing splice does changes. A setting splice reads is refused, since taking its line out would change it. */
    public fun removeLines(parts: List<SwitchedOff>): TopologyWriteResult {
        val used = parts.filterNot { it.inert }.map {
            TopologyFinding(it.part, "is a setting splice reads; change it in $TOPOLOGY_FILE", it.line)
        }
        if (used.isNotEmpty()) return TopologyWriteResult.Refused(used)
        val existing = Files.readString(path)
        val current = parse(existing).off
        if (!current.containsAll(parts)) return refused(CHANGED_SINCE_READ)
        val changed = ConfigParts(existing).removed(parts.map { it.part })
        return land(existing, changed, tree(parse(existing)))
    }

    /** splice.toml with its `[modes.<name>]` tables as [patch] makes them from the file as it is now, under the same
     *  lock and backup as [write]. They are read apart from the schema, so the text is read back here as well: one that
     *  does not say what was asked, or changed anything else, is not written. */
    internal fun patched(patch: ModeTablesPatch): TopologyWriteResult {
        val existing = Files.readString(path)
        val edit = patch.of(existing)
        val drift = edit.driftFrom(existing)
        return when {
            drift != null -> TopologyWriteResult.Refused(listOf(TopologyFinding(drift, UNEXPRESSIBLE)))
            edit.text == existing -> TopologyWriteResult.Written(null)
            else -> commit(existing, edit.text)
        }
    }

    private fun land(existing: String, composed: String, wanted: JsonObject): TopologyWriteResult {
        val landed = Cancellables.runCatchingCancellable { tree(parse(composed)) }.getOrElse { failure ->
            return refused("the edit would not parse, so nothing was written: ${SafeFailureText.render(failure)}")
        }
        val drift = keys.firstDifference(landed, wanted, emptyList())
        return when {
            drift != null -> TopologyWriteResult.Refused(
                listOf(TopologyFinding(drift.joinToString("."), UNEXPRESSIBLE)),
            )
            composed == existing -> TopologyWriteResult.Written(null)
            else -> commit(existing, composed)
        }
    }

    /** The re-read and the rename under [TopologyFileLock], so a second save cannot pass the same re-read. */
    private fun commit(existing: String, composed: String): TopologyWriteResult = TopologyFileLock.held(path) {
        if (Files.readString(path) != existing) {
            refused(CHANGED_SINCE_READ)
        } else {
            val target = TopologyFileTarget.of(path)
            val backup = backupOf(existing)
            val made = !Files.exists(backup)
            if (made) SecureFile.writeAtomic0600(backup, existing)
            Cancellables.runCatchingCancellable { SecureFile.writeAtomic0600(target, composed) }.onFailure {
                if (made) {
                    HandledFailures.recordResult(
                        Cancellables.runCatchingCancellable { Files.deleteIfExists(backup) },
                        "topology_writer.cleanup_backup_after_write_failure",
                    )
                }
                throw it
            }
            dropOldBackups(backup)
            TopologyWriteResult.Written(backup)
        }
    }

    /** Where [existing]'s backup goes. The backup is written 0600; a directory that could not be held
     *  0700 shows backup NAMES (a time and a hash prefix), never their bytes, so it does not stop the
     *  edit, and the state dir above it is held owner-only at every daemon start. */
    private fun backupOf(existing: String): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(existing.toByteArray())
        val hash = HexFormat.of().formatHex(digest).take(HASH_PREFIX)
        val _ = SecureFile.ownerOnlyDirectory(backups)
        return backups.resolve(TopologyBackupName.of(path, Instant.ofEpochMilli(clock()), hash))
    }

    /** Every backup past the newest [BACKUPS_KEPT], counting [kept], the one this write reports, which
     *  is never deleted. One that cannot be deleted now goes at a later edit; the write it follows has
     *  already landed. */
    private fun dropOldBackups(kept: Path) {
        val listed = Cancellables.runCatchingCancellable {
            listing.list(backups).filter { it.fileName != kept.fileName && TopologyBackupName.isBackupOf(path, it) }
        }
        val others = listed.getOrElse { failure ->
            HandledFailures.record("topology_writer.list_backups", failure)
            return
        }
        others.sortedByDescending { it.fileName.toString() }.drop(BACKUPS_KEPT - 1).forEach { old ->
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable { Files.deleteIfExists(old) },
                "topology_writer.delete_old_backup",
            )
        }
    }

    private fun refused(message: String): TopologyWriteResult =
        TopologyWriteResult.Refused(listOf(TopologyFinding(TOPOLOGY_FILE, message)))
}
