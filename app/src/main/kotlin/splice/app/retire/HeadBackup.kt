// NEW: head-catalog (gw-retire). The dated backup retiring a head leaves, and the way back from it. Retiring copies
// every entry splice laid (HeadFolderLayout) and the head's command link into `<state>/head-backups/<key>/<local time>/`
// with a manifest naming each by its original path, kind and sha256, and only once all of it is there does it remove
// them, so a retirement that cannot finish its backup changes nothing. Restoring puts each back exactly as it was (a
// file's bytes and mode, a link's target, a dir), and first refuses, naming it, any path that now holds something
// other than what retiring left there: restore never writes over what the person changed since. The backup stays.
package splice.app.retire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.client.ClaudeModelLists
import splice.client.HeadFolderLayout
import splice.client.LaidKind
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink

/** One entry of a backup: where it was, what it was, its sha256 (a file's bytes, a link's target), where the backup
 *  holds it, and for the file retiring edited, the sha256 of what it left there. */
@Serializable
internal data class BackupEntry(
    val path: String,
    val kind: String,
    val sha256: String? = null,
    val target: String? = null,
    val stored: String? = null,
    @SerialName("left_sha256") val leftSha256: String? = null,
)

/** A backup's manifest: the head, when it was retired, the lane `claude` was on when its head was retired, and every
 *  entry. */
@Serializable
internal data class BackupManifest(
    val key: String,
    val command: String,
    @SerialName("retired_at") val retiredAt: String,
    val lane: String? = null,
    val entries: List<BackupEntry> = emptyList(),
)

/** What retiring moves for one head: its command [link] (null when splice has none), the [laid] entries of its
 *  [folder], children before the dir that holds them, and the folder's .claude.json [state] to edit (null to leave
 *  it). */
internal data class RetirePlan(
    val folder: Path?,
    val link: Path?,
    val laid: List<Pair<Path, LaidKind>>,
    val state: Path?,
)

/** A retirement done: its [backup], the paths that would not go ([stuck]), which the backup holds too, and the ones
 *  written to while they were backed up ([changed]), which stay as they are. */
internal data class Retired(val backup: Path, val stuck: List<String>, val changed: List<String>)

/** Records a finished [backup] before anything it holds is removed, so what is removed can always be restored. */
internal fun interface RetireRecord {
    operator fun invoke(backup: Path)
}

internal class HeadBackup(private val root: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /** Backs up [plan] for [key], has it recorded ([record]), then removes what it holds, and answers the backup's
     *  folder. [lane] is the lane `claude` was on, for the head `claude` runs on. A failure before anything is removed
     *  leaves no backup. */
    fun retire(key: String, command: String, plan: RetirePlan, lane: String?, record: RetireRecord): Retired {
        val now = LocalDateTime.now()
        val dir = fresh(root.resolve(key), now.format(STAMP))
        val entries = try {
            backUp(dir, plan).also { held ->
                val manifest = BackupManifest(key, command, now.toString(), lane, held.map { it.first })
                val body = json.encodeToString(BackupManifest.serializer(), manifest)
                SecureFile.writeAtomic0600(dir.resolve(BACKUP_MANIFEST), body)
                record(dir)
            }
        } catch (failure: java.io.IOException) {
            discard(dir, failure)
            throw failure
        }
        val removals = entries.groupBy({ (entry, edited) -> remove(entry, edited) }, { it.first.path })
        return Retired(dir, removals[Removal.STUCK].orEmpty(), removals[Removal.CHANGED].orEmpty())
    }

    /** The manifest of the backup at [dir], or null when it cannot be read. */
    fun manifest(dir: Path): BackupManifest? = try {
        json.decodeFromString(BackupManifest.serializer(), Files.readString(dir.resolve(BACKUP_MANIFEST)))
    } catch (failure: java.io.IOException) {
        HandledFailures.record("retire.head_backup.read_manifest", failure)
        null
    } catch (failure: kotlinx.serialization.SerializationException) {
        HandledFailures.record("retire.head_backup.parse_manifest", failure)
        null
    }

    /** The paths that hold something now other than what retiring left there, which restore will not write over. */
    fun conflicts(manifest: BackupManifest): List<String> = manifest.entries.filter { !restorable(it) }.map { it.path }

    /** Moves each of [paths], one of [conflicts], into a dated folder of the backup at [dir], and answers that folder:
     *  what the person changed since is kept before restore writes there. */
    fun setAside(dir: Path, manifest: BackupManifest, paths: List<String>): Path {
        val aside = fresh(dir.resolve(REPLACED), LocalDateTime.now().format(STAMP))
        val moved = manifest.entries.filter { it.path in paths }.sortedBy { Path.of(it.path).nameCount }
        for ((at, entry) in moved.withIndex()) {
            val path = Path.of(entry.path)
            // A dir set aside took what it held with it.
            if (Files.exists(path, NOFOLLOW_LINKS)) Files.move(path, aside.resolve("${at + 1}-${path.fileName}"))
        }
        return aside
    }

    /** The copies in the backup at [dir] that are gone or no longer what [manifest] recorded, which restore will put
     *  nothing back from. */
    fun damaged(dir: Path, manifest: BackupManifest): List<String> = manifest.entries
        .filter { it.kind == FILE_KIND || it.kind == EDITED }
        .map { it to dir.resolve(it.stored.orEmpty()) }
        .filterNot { (entry, copy) -> sound(entry, copy) }
        .map { (_, copy) -> copy.toString() }

    /** Puts back every entry of [manifest] from [dir], parents first; an entry already as it was is left. */
    fun restore(dir: Path, manifest: BackupManifest) {
        for (entry in manifest.entries.sortedBy { Path.of(it.path).nameCount }) {
            val path = Path.of(entry.path)
            when (entry.kind) {
                DIR -> Files.createDirectories(path)
                LINK -> if (!Files.exists(path, NOFOLLOW_LINKS)) {
                    Files.createSymbolicLink(path, Path.of(entry.target.orEmpty()))
                }
                else -> if (!Files.exists(path, NOFOLLOW_LINKS) || !holds(path, entry.sha256)) {
                    putBack(dir.resolve(entry.stored.orEmpty()), path)
                }
            }
        }
    }

    private fun sound(entry: BackupEntry, copy: Path): Boolean = try {
        Files.isRegularFile(copy, NOFOLLOW_LINKS) && sha(copy) == entry.sha256
    } catch (failure: java.io.IOException) {
        HandledFailures.record("retire.head_backup.read_copy", failure)
        false
    }

    /** [copy] put at [path] with its bytes and mode, staged beside it so [path] never holds part of it. */
    private fun putBack(copy: Path, path: Path) {
        val staged = path.resolveSibling("${path.fileName}.splice-restore")
        try {
            Files.copy(copy, staged, REPLACE_EXISTING, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
            Files.move(staged, path, REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    /** Takes the half-written backup at [dir] away. It holds the head's links as links, and a link there is removed
     *  itself, never followed: what it points at is the person's. What will not go is said with [failure]. */
    @OptIn(ExperimentalPathApi::class)
    private fun discard(dir: Path, failure: java.io.IOException) {
        try {
            dir.deleteRecursively()
        } catch (left: java.io.IOException) {
            HandledFailures.record("retire.head_backup.discard", left)
            failure.addSuppressed(left)
        }
    }

    /** Each entry copied into [dir], with the edited .claude.json's new content beside it (null for every other). */
    private fun backUp(dir: Path, plan: RetirePlan): List<Pair<BackupEntry, String?>> {
        val out = mutableListOf<Pair<BackupEntry, String?>>()
        plan.laid.forEach { (path, kind) -> out.add(stored(dir, inFolder(plan, path), path, kind) to null) }
        plan.state?.let { state -> edited(dir, inFolder(plan, state), state)?.let { out.add(it) } }
        plan.link?.let { link -> out.add(stored(dir, "$BIN/${link.fileName}", link, LaidKind.LINK) to null) }
        return out
    }

    private fun stored(dir: Path, name: String, path: Path, kind: LaidKind): BackupEntry {
        val into = dir.resolve(name)
        Files.createDirectories(into.parent)
        return when (kind) {
            LaidKind.DIR -> BackupEntry(path.toString(), DIR).also { Files.createDirectories(into) }
            LaidKind.LINK -> {
                val target = Files.readSymbolicLink(path)
                Files.createSymbolicLink(into, target)
                BackupEntry(path.toString(), LINK, sha(target.toString().toByteArray()), target.toString(), name)
            }
            LaidKind.FILE -> {
                Files.copy(path, into, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                BackupEntry(path.toString(), FILE_KIND, sha(into), stored = name)
            }
        }
    }

    /** The .claude.json at [state] kept whole, and what it holds less splice's keys; null when it holds none. Both are
     *  read from the copy, so a write by Claude Code meanwhile cannot put different bytes in each. */
    private fun edited(dir: Path, name: String, state: Path): Pair<BackupEntry, String>? {
        val into = dir.resolve(name)
        Files.createDirectories(into.parent)
        Files.copy(state, into, COPY_ATTRIBUTES)
        val original = ClaudeModelLists.read(into) ?: return null
        val kept = JsonObject(original.filterKeys { it !in HeadFolderLayout.stateKeys })
        if (kept.size == original.size) return null
        val left = json.encodeToString(JsonObject.serializer(), kept) + "\n"
        return BackupEntry(state.toString(), EDITED, sha(into), stored = name, leftSha256 = sha(left.toByteArray())) to
            left
    }

    /** Takes [entry] from where it was, or for the edited .claude.json, leaves [edited] there. What was written to
     *  since it was backed up is not in the backup, so it stays. */
    private fun remove(entry: BackupEntry, edited: String?): Removal = try {
        val path = Path.of(entry.path)
        when {
            entry.sha256 != null && Files.exists(path, NOFOLLOW_LINKS) && !asBackedUp(entry, path) -> Removal.CHANGED
            edited != null -> Removal.DONE.also { SecureFile.writeAtomic0600(path, edited) }
            else -> Removal.DONE.also { Files.deleteIfExists(path) }
        }
    } catch (failure: java.io.IOException) {
        HandledFailures.record("retire.head_backup.remove_entry", failure)
        Removal.STUCK
    }

    // The edited .claude.json may be a link to the person's file, read through it as its copy was.
    private fun asBackedUp(entry: BackupEntry, path: Path): Boolean = when (entry.kind) {
        LINK -> path.isSymbolicLink() && Files.readSymbolicLink(path).toString() == entry.target
        EDITED -> sha(path) == entry.sha256
        else -> holds(path, entry.sha256)
    }

    /** Whether [path] is a file of its own whose bytes have [sha256]. */
    private fun holds(path: Path, sha256: String?): Boolean = !path.isSymbolicLink() && sha(path) == sha256

    /** Where the backup holds [path]: by its path in the head's folder, or by its name for the command link. */
    private fun inFolder(plan: RetirePlan, path: Path): String =
        "$FOLDER_KIND/" + (plan.folder?.relativize(path)?.toString() ?: path.fileName.toString())

    private fun restorable(entry: BackupEntry): Boolean {
        val path = Path.of(entry.path)
        if (!Files.exists(path, NOFOLLOW_LINKS)) return true
        return when (entry.kind) {
            DIR -> path.isDirectory(NOFOLLOW_LINKS)
            LINK -> path.isSymbolicLink() && Files.readSymbolicLink(path).toString() == entry.target
            // What retiring left there, or already the original, which an earlier restore put back.
            EDITED -> holds(path, entry.leftSha256) || holds(path, entry.sha256)
            else -> holds(path, entry.sha256)
        }
    }

    /** [parent]/[stamp], or with `-2`, `-3`... when a backup of the same second is there already. */
    private fun fresh(parent: Path, stamp: String): Path {
        var n = 1
        var dir = parent.resolve(stamp)
        while (Files.exists(dir, NOFOLLOW_LINKS)) dir = parent.resolve("$stamp-${++n}")
        return Files.createDirectories(dir)
    }

    private fun sha(path: Path): String = sha(Files.readAllBytes(path))

    private fun sha(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

private enum class Removal { DONE, STUCK, CHANGED }

private const val BACKUP_MANIFEST = "manifest.json"
private const val FOLDER_KIND = "folder"
private const val BIN = "bin"
private const val REPLACED = "replaced"
private const val FILE_KIND = "file"
private const val LINK = "link"
private const val DIR = "dir"
private const val EDITED = "edited"

// why: the backup's folder name, local time to the second, in a form every file system takes.
private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss")
