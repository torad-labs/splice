// NEW: V4-128, FEATURES.md 4.7 and 6 — the structured writer behind PUT /api/topology.
//
// IT EDITS, IT DOES NOT REGENERATE. The console sends a whole topology; the writer compares it with
// what splice.toml declares today, key by key over the canonical JSON trees of the two, and touches
// only the statements whose value moved. Every other byte, comments and blank lines and the
// operator's own ordering included, is kept. The edits, by what the diff found:
//
//   CHANGED   a key whose value differs: the value on its line is rewritten in place and a comment
//             after it survives. A key held INSIDE an inline value (`quirks = { store = true }`) is
//             edited by rewriting that inline value whole.
//   ADDED     a key the file does not state: a scalar or array goes on a new line after the last key
//             of its table (or after its dotted siblings when the table is spelled with dotted keys),
//             and a new TABLE is appended at the end of the file as `[path]` sections.
//   REMOVED   a key the request no longer carries: its line is deleted, and a table leaves with its
//             header, its keys and every sub-table under it. Comments between tables stay.
//   ARRAYS    compare whole. An array spelled as `[[path]]` sections is replaced by the new sections
//             at the position of the first; any other array is one inline value.
//
// THE ARTIFACT IS VERIFIED, NOT THE INTENT. The composed text is parsed by the SAME loader the daemon
// boots with ([TopologyParse], TopologyLoader.parse in production) and must decode to exactly the
// requested topology. A patch that wrote something plausible but different is refused, and a refusal
// of any kind leaves splice.toml byte-identical: nothing is written until every check has passed.
//
// BACKUP FIRST, DATED, NEVER CLOBBERED. Before the move the file is copied to
// `splice.toml.bak-<utc second>-<sha-256 prefix of the old bytes>` ([TopologyBackupName]). The name
// carries the content hash, so a second backup with the same name holds the same bytes and is left
// alone rather than overwritten. The write itself is a temp file and an ATOMIC_MOVE, after re-reading
// the file to refuse when someone else changed it since the read. A write that fails there removes
// the backup it made: the file still holds those bytes, and a retry loop piled one up per attempt.
//
// THE BACKUPS ARE SPLICE'S, IN SPLICE'S DIRECTORY (V4-284). They go to [backups], a directory splice
// owns under its state dir (StatePaths.configBackupsDir), never beside splice.toml: a config
// directory linked into a dotfiles repo (Stow folds whole directories) put every backup, header
// secrets included, inside the repo. Only names in the writer's own shape are splice's, so the cap
// never deletes a copy the operator keeps as `splice.toml.bak-2026-09-01`, and it never deletes the
// backup the write reports, whatever the clock said when the others were made.
//
// A LINK STAYS A LINK (V4-279). A dotfiles-managed splice.toml is a symlink, and a rename onto the
// link replaced it with a regular file, so the dotfiles copy silently stopped getting edits. The new
// bytes land at the link's target ([TopologyFileTarget]).
//
// OWNER-ONLY AND CAPPED (V4-275). splice.toml can hold header secrets (extra_headers), and so does
// every backup of it: both are written 0600 from the instant they exist (SecureFile), the backups in
// a 0700 directory, and only the newest BACKUPS_KEPT backups stay. Before, both landed at the umask
// and every edit's backup stayed.
//
// :core IS ktoml-FREE (module law), which is why the parser is injected and TomlScan.kt reads TOML
// only as far as statement boundaries: tables, keys, and where each value starts and ends.
package splice.core.topology

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.compaction.CompactionInstructions
import splice.core.config.ConfigService
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.config.StatePaths
import splice.core.model.ClientModelRows
import splice.core.model.HeadDiscoveredModels
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SystemPromptLayers
import splice.core.topology.catalog.FirstModelSelection
import splice.core.topology.gateway.GatewayMoveChecks
import splice.core.topology.gateway.HeadFallbacks
import splice.core.topology.toml.TomlKeys
import splice.core.topology.toml.TomlPatch
import splice.core.topology.toml.TomlTextPatch
import splice.core.util.Cancellables
import splice.core.util.DirectoryListing
import splice.core.util.FilesListing
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import splice.core.util.WallClock
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

// why: 12 hex characters of the file's SHA-256, carried as the write's precondition token. Long
// enough that two concurrent edits cannot collide by accident, short enough to pass in a header.
private const val HASH_PREFIX = 12

// why: enough to walk a session of console edits back one by one. Each backup is a whole copy of
// splice.toml, header secrets included, so they are not kept forever; the name's UTC stamp sorts them.
private const val BACKUPS_KEPT = 10
private const val TOPOLOGY_FILE = "splice.toml"
private const val UNEXPRESSIBLE = "the writer cannot express this edit; nothing was written"
private const val CHANGED_SINCE_READ =
    "$TOPOLOGY_FILE changed while this write was prepared; nothing was written, read it again"

// why: a save holds the lock across one re-read, one compare and one rename, well under a second. A holder
// past five seconds is wedged, and the save fails rather than parking a console request or a CLI behind it.
private const val TOPOLOGY_LOCK_WAIT_MS = 5_000L

// why: ten milliseconds between tries keeps a contended save prompt without spinning a core.
private const val TOPOLOGY_LOCK_POLL_MS = 10L

/** splice.toml text to the topology it declares — TopologyLoader.parse in production, the loader the
 *  daemon boots with, so the writer's verdict and the next boot's cannot differ. */
public fun interface TopologyParse {
    public operator fun invoke(text: String): Topology
}

/** V4-279: where a rewrite of splice.toml lands, for both of its writers (this one and `splice add`'s):
 *  the file itself, or the target of the link the operator configured, so the link stays theirs.
 *  SecureFile does not follow links, by design: it also writes credentials, where a planted link must
 *  never redirect a secret; a config the operator linked on purpose is resolved here instead. */
public object TopologyFileTarget {
    public fun of(configured: Path): Path =
        if (Files.isSymbolicLink(configured)) configured.toRealPath() else configured
}

/** One cross-process lock over every save's re-read, compare and rename. Two saves
 *  that read the same bytes both passed the staleness check, and the later rename discarded the earlier edit
 *  while both reported success. The lock is an empty `.<name>.lock` beside the file's real target, the one place
 *  every writer of that file agrees on whatever folder it started from. It is never removed, so a waiting
 *  process locks the same inode as the holder, and a holder past [TOPOLOGY_LOCK_WAIT_MS] fails the save.
 *
 *  Round 6: this process's saves also take [inProcess] around the lock file's whole channel, from open to close,
 *  as KeyStore's writes do. A POSIX record lock belongs to the process, and closing any descriptor of the file
 *  drops it: a save closing its channel after another save here had locked through its own would have let a
 *  third process in mid-rename. */
public object TopologyFileLock {
    @PublishedApi
    internal val inProcess: ReentrantLock = ReentrantLock()

    public inline fun <T> held(configured: Path, write: () -> T): T {
        enter(configured)
        try {
            return open(configured).use { channel -> acquire(channel, configured).use { write() } }
        } finally {
            inProcess.unlock()
        }
    }

    @PublishedApi
    internal fun enter(configured: Path) {
        if (!inProcess.tryLock(TOPOLOGY_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            throw FileSystemException("$configured", null, "another save of this file in this process is still running")
        }
    }

    @PublishedApi
    internal fun open(configured: Path): FileChannel {
        // A link that no longer resolves still gets a lock, beside the path the operator gave, so the save
        // goes on to the re-read that refuses it instead of failing here first.
        val target = Cancellables.runCatchingCancellable { TopologyFileTarget.of(configured) }
            .fold(
                onSuccess = { it },
                onFailure = { failure ->
                    HandledFailures.record("topology_writer.resolve_lock_target", failure)
                    configured
                },
            )
            .toAbsolutePath()
        val lock = target.resolveSibling(".${target.fileName}.lock")
        return FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    }

    /** Only another process can hold the file lock here: this one's saves already wait on [inProcess]. */
    @PublishedApi
    internal fun acquire(channel: FileChannel, configured: Path): FileLock {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TOPOLOGY_LOCK_WAIT_MS)
        while (true) {
            channel.tryLock()?.let { return it }
            if (System.nanoTime() >= deadline) {
                throw FileSystemException("$configured", null, "another save of this file is still running")
            }
            Thread.sleep(TOPOLOGY_LOCK_POLL_MS)
        }
    }
}

/** V4-284: the one spelling of a backup's name, `<config name>.bak-<utc second>-<hash prefix>`, for the
 *  writer that makes them and the daemon start that tightens the ones an older splice left beside the
 *  config. A name of any other shape is not splice's: nothing writes, caps or tightens it. */
public object TopologyBackupName {
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    public fun of(config: Path, at: Instant, hash: String): String = "${config.fileName}.bak-${stamp.format(at)}-$hash"

    public fun isBackupOf(config: Path, file: Path): Boolean =
        Regex(Regex.escape("${config.fileName}") + "\\.bak-\\d{8}T\\d{6}Z-[0-9a-f]{$HASH_PREFIX}")
            .matches(file.fileName.toString())
}

/** One reason a write was refused: the dotted path of the key it concerns and what is wrong. A boot finding can also
 *  come from splice's environment or its saved settings ([origin]), where [path] is the variable or the saved key. */
public data class TopologyFinding(
    val path: String,
    val message: String,
    val line: Int? = null,
    val origin: Origin = Origin.File,
    /** Where the value a finding names can be moved to, when the fix is a move; the fix session offers it. */
    val move: GatewayMove? = null,
) {
    /** Where a finding was read, which says where it is fixed. Until the retry and fold knobs retired in 0.4.0, every
     *  finding was splice.toml's; a retired knob can also be set in splice's environment or in the settings splice
     *  saved in its state folder, and the fix session reads the origin to offer its move. */
    public sealed class Origin {
        /** splice.toml, at the finding's key path and line. */
        public data object File : Origin()

        /** The environment variable [name], which only the shell profile or service that sets it can unset. */
        public data class Environment(val name: String) : Origin()

        /** The setting [key] saved in [file], the state folder's config.json, which the fix session can clear. */
        public data class Saved(val file: Path, val key: String) : Origin()

        /** The mode [name] splice carries (modes/README.md): fixed in its folder, modes/<name>, and the build. */
        public data class Mode(val name: String) : Origin()
    }

    /** True when the finding is splice.toml's own, which the fix session can change in the file. */
    public val inFile: Boolean get() = origin == Origin.File

    /** The finding as one line for a person: the key path, the line it sits on when known, and the reason. */
    public fun text(): String = "$path${line?.let { " (line $it)" }.orEmpty()}: $message"
}

/** Where a value goes to when a finding is fixed by moving it: [key] in the table [table] (both spelled as TOML), with
 *  [value] as written there, or, when it is null, the value of the line the finding names. [keepsSource] leaves that
 *  line where it is; every other move takes it out of where it was. [companions] are keys of that line's table that
 *  move with it, each with the value on its own line: a head's standing prompt is text, file and mode together
 *  (HeadFallbacks), and half of it on the provider would serve another prompt and leave the rest a new warning. */
public data class GatewayMove(
    val table: String,
    val key: String,
    val value: String?,
    val keepsSource: Boolean,
    val companions: List<String> = emptyList(),
) {
    /** Every key the move puts in [table]: [key], then its [companions]. */
    val keys: List<String> get() = listOf(key) + companions

    /** [keys] as a person reads them: `a`, `a and b`, `a, b and c`. */
    val named: String
        get() = keys.dropLast(1).joinToString(", ").let { if (it.isEmpty()) key else "$it and ${keys.last()}" }
}

/** What a write did. A refusal is a value, never a throw: the route answers it as findings. */
public sealed class TopologyWriteResult {
    /** Written, with the backup taken first; null when the request matched the file and nothing moved. */
    public data class Written(val backup: Path?) : TopologyWriteResult()

    /** Refused; splice.toml is byte-identical to before the call. */
    public data class Refused(val findings: List<TopologyFinding>) : TopologyWriteResult()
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
    public fun current(): JsonObject = tree(parse(Files.readString(path)))

    /** [topology] as its canonical tree: TOML key names, defaults omitted, key quoting removed. */
    public fun tree(topology: Topology): JsonObject =
        keys.canonical(json.encodeToJsonElement(Topology.serializer(), topology)).jsonObject

    /** Write [requested], which the caller built from [basedOn]: the tree it read ([current], or [tree] of the
     *  topology it parsed). The file is patched from what it holds now to [requested], so a change that landed after
     *  the caller's read would be patched back out with nothing said; such a write is refused instead, to be read
     *  again (config audit, Nov 2026: a capture toggle and a command's setting saved together lost one of the two).
     *  The trees are compared, not the bytes, so a comment edited meanwhile neither refuses nor is lost. */
    public fun write(requested: Topology, basedOn: JsonObject): TopologyWriteResult {
        val existing = Files.readString(path)
        val (stored, held) = Cancellables.runCatchingCancellable { parse(existing).let { it to tree(it) } }
            .getOrElse { failure ->
                val why = SafeFailureText.render(failure)
                return refused("$TOPOLOGY_FILE on disk does not parse, so it cannot be edited: $why")
            }
        // An edit is refused for what it brings: a finding the file already carries (a head whose roster the endpoint
        // did not list at start) is not the doing of removing another command, or of changing a window.
        val findings by lazy {
            val standing = TopologyChecks(stored, discovered, backups, withRosters = true).findings().toSet()
            TopologyChecks(requested, discovered, backups, withRosters = true).findings().filterNot { it in standing }
        }
        return when {
            held != basedOn -> refused(CHANGED_SINCE_READ)
            stored.harnesses != requested.harnesses -> TopologyWriteResult.Refused(
                listOf(TopologyFinding("harnesses", "edit harness declarations directly in splice.toml")),
            )
            findings.isNotEmpty() -> TopologyWriteResult.Refused(findings)
            else -> tree(requested).let { wanted -> land(existing, TomlPatch(existing, wanted).compose(held), wanted) }
        }
    }

    /** splice.toml as [patch] makes it from the file as it is now, under the same lock and backup as [write]: a table
     *  read apart from the schema (`[modes.<name>]`, ModeTableWrite) is written this way, every other line kept. */
    internal fun patched(patch: TomlTextPatch): TopologyWriteResult {
        val existing = Files.readString(path)
        val composed = patch.of(existing)
        return if (composed == existing) TopologyWriteResult.Written(null) else commit(existing, composed)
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

/** The checks the decode does not make but the daemon would trip on at boot: an undeclared provider, a
 *  bad or shared port, a roster that builds no catalog, an override the daemon would ignore. One list,
 *  shared by the console writer (which refuses an edit with it) and fail-closed boot (which refuses to
 *  serve with it), so neither can drift from the other. Each finding names a key path and never a value.
 *
 *  [stateBase] only satisfies the knob check; nothing here reads state. */
public object TopologyFindings {
    public fun of(
        topology: Topology,
        discovered: HeadDiscoveredModels = HeadDiscoveredModels { emptyList() },
        stateBase: Path,
        rosters: Boolean = true,
        configDir: Path? = null,
    ): List<TopologyFinding> = TopologyChecks(topology, discovered, stateBase, rosters, configDir).findings()

    /** What boots and is said, never a refusal: a value a 0.6.4 file left on a head that its provider should hold for
     *  the gateway (GatewayMoveChecks), which the gateway serves from the head meanwhile (HeadFallbacks), and a pooled
     *  provider's row that a later row of the same model replaces (GatewayProviderRoute.replacedRows). */
    public fun warnings(topology: Topology): List<TopologyFinding> = GatewayMoveChecks(topology).warnings() +
        HeadFallbacks(topology).routes().values.flatMap { it.replacedRows() }
}

/** The checks the loader does not make at decode time but the daemon would trip on at boot. */
private class TopologyChecks(
    private val topology: Topology,
    private val discovered: HeadDiscoveredModels,
    private val stateBase: Path,
    private val withRosters: Boolean,
    /** The topology's directory, which a head's relative `system_prompt_file` resolves against; null skips the
     *  prompt check, since against any other directory it would refuse a file the daemon reads fine. */
    private val configDir: Path? = null,
) {
    /** A strip pattern the resolver quotes in backticks: the operator's text, which a finding never repeats. */
    private val quotedPattern = Regex("`[^`]*`")

    fun findings(): List<TopologyFinding> =
        references() + auth() + ports() + (if (withRosters) rosters() else statics()) + knobs() + prompts() +
            compaction() + daemon() + remotes() + relays() + ServerChecks(topology, configDir).findings() +
            UpstreamChecks(topology.providers, topology.server.upstreams.keys).findings() +
            HourlyPrices(topology.providers).findings() +
            topology.telemetry.operator.findings() +
            topology.providers.mapNotNull { (key, provider) -> provider.forwarded.finding(key) } +
            topology.providers.mapNotNull { (key, provider) ->
                ClientModelRows(provider.models).refusal()?.let { TopologyFinding("providers.$key", it) }
            } +
            CustomProviderChecks(topology, configDir).findings() + DoorChecks(topology).findings() +
            LaunchProfileChecks(topology).findings() + GatewayMoveChecks(topology).findings() +
            topology.harnessCatalog.findings

    /** An auth kind its provider's dialect cannot carry, asked the way head assembly asks it ([AuthCompatibility]), so
     *  the pairing refuses boot with every other finding instead of skipping that head behind a running daemon. */
    private fun auth(): List<TopologyFinding> = topology.heads.mapNotNull { (key, head) ->
        topology.providers[head.provider]?.let { provider ->
            AuthCompatibility.refusal(key, head.provider, provider)?.let { why ->
                val fix = "change the provider's auth kind or dialect, or name another provider"
                TopologyFinding("heads.$key.provider", "$why; $fix")
            }
        }
    }

    /** The `[daemon]` values the decode accepts but nothing can act on, which would otherwise leave the file looking
     *  configured: an `update_channel` releases are not published on leaves the updater following nothing, and a
     *  `reserved_peer_names` entry no peer could register under leaves the name meant open to any peer. */
    private fun daemon(): List<TopologyFinding> = listOfNotNull(
        topology.daemon.updateChannel?.takeUnless { it == "stable" || it == "beta" }?.let {
            TopologyFinding("daemon.update_channel", "must be \"stable\" or \"beta\"")
        },
        topology.daemon.reservedPeerNames?.takeUnless { names -> names.all(Regex(PEER_NAME_PATTERN)::matches) }?.let {
            val rule = "each entry must be a peer name: a lowercase letter, then 1 to 31 of a-z, 0-9 or -"
            TopologyFinding("daemon.reserved_peer_names", rule)
        },
    )

    /** V4-36 and V4-124: a standing prompt the head build would refuse is a finding here, built the way
     *  HeadServerFactory builds it, so a table setting both keys, an unreadable file, a relative project root or a
     *  bad strip pattern refuses boot with every other finding instead of throwing when the head starts. */
    private fun prompts(): List<TopologyFinding> {
        val dir = configDir ?: return emptyList()
        val heads = topology.heads.mapNotNull { (key, head) ->
            val field = if (head.systemPromptFile != null) "system_prompt_file" else "system_prompt"
            refusal { head.systemPromptFor(key, dir).resolve() }?.let { TopologyFinding("heads.$key.$field", it) }
        }
        // A strip key the head build would refuse (both set, an unreadable file, no pattern, a bad regex). A provider's
        // serves the gateway and every head on it that sets none, so it is checked on the provider's table.
        val stripRefusal = { table: String, served: ServingSelection, key: String ->
            val field = if (served.systemPromptStripFile != null) "system_prompt_strip_file" else "system_prompt_strip"
            refusal { served.systemPromptStripFor(key, dir)?.resolve() }?.let { TopologyFinding("$table.$field", it) }
        }
        val strips = topology.heads.mapNotNull { (key, head) -> stripRefusal("heads.$key", head, key) } +
            topology.providers.mapNotNull { (key, provider) ->
                stripRefusal("providers.$key", ServingSelection.Gateway(key, provider, "", ""), key)
            }
        val projects = topology.projects.flatMap { (root, project) ->
            val own = refusal { SystemPromptLayers(HeadSystemPrompt(), mapOf(root to project)) }
            val perHead = if (own != null) {
                emptyList()
            } else {
                project.heads.keys.mapNotNull { key ->
                    refusal { SystemPromptLayers(HeadSystemPrompt(), mapOf(root to project), key) }
                        ?.let { TopologyFinding("projects.$root.heads.$key", it) }
                }
            }
            listOfNotNull(own?.let { TopologyFinding("projects.$root", it) }) + perHead
        }
        return heads + strips + projects
    }

    /** Section 7 under the fail-closed law: the [compaction] table built the way the daemon builds it, so a table its
     *  resolver refuses (both keys, a blank or repeated model, a repeated project) refuses boot with every other
     *  finding instead of throwing when the daemon starts, and so does a `file =` it cannot read. A running daemon
     *  whose file goes unreadable later only disables that rule. */
    private fun compaction(): List<TopologyFinding> {
        val dir = configDir ?: return emptyList()
        var built: CompactionInstructions? = null
        val refused = refusal {
            CompactionInstructions(topology.compaction, dir, log = LogSink { }).also { built = it }
        }
        val unreadable = built?.unreadable().orEmpty().map { source ->
            "compaction $source; make the file readable, fix the path (a relative one is under splice.toml's " +
                "directory), or remove the key"
        }
        return (listOfNotNull(refused) + unreadable).map { TopologyFinding("compaction", it) }
    }

    /** Builds one standing prompt the way the head build does; a refusal throws. */
    private fun interface PromptBuild {
        fun build(): Any?
    }

    /** Why [prompt] refused, in the resolver's own sentence with any quoted pattern left out, or null when it built. */
    private fun refusal(prompt: PromptBuild): String? = Cancellables.runCatchingCancellable { prompt.build() }.fold(
        onSuccess = { null },
        onFailure = { failure ->
            val said = (failure as? IllegalArgumentException)?.message ?: SafeFailureText.render(failure)
            "${said.replace(quotedPattern, "a pattern")}; correct the table"
        },
    )

    private fun references(): List<TopologyFinding> = topology.heads
        .filter { (_, head) -> head.provider !in topology.providers }
        .map { (key, head) ->
            TopologyFinding(
                "heads.$key.provider",
                "the provider this head names is not declared under [providers]; declare it, or name one that is",
            )
        }

    private fun ports(): List<TopologyFinding> {
        val range = "${validPortRange.first}-${validPortRange.last}"
        val invalid = topology.invalidPortHeads().map { (key, port) ->
            TopologyFinding("heads.$key.port", "port $port is outside $range; use a port in that range")
        }
        val share = topology.share
        val sharing = listOfNotNull(
            TopologyFinding(SHARE_PORT_OWNER, "port ${share.port} is outside $range; use a port in that range")
                .takeIf { share.enabled && share.port !in validPortRange },
        )
        val shared = topology.portCollisions().flatMap { (port, owners) ->
            owners.map { owner ->
                val at = when (owner) {
                    in topology.heads -> "heads.$owner.port"
                    SHARE_PORT_OWNER -> SHARE_PORT_OWNER
                    SERVER_LISTEN_OWNER -> SERVER_LISTEN_OWNER
                    else -> "daemon.control_port"
                }
                TopologyFinding(at, "port $port is shared by ${owners.joinToString(", ")}; give each its own port")
            }
        }
        return invalid + sharing + shared
    }

    /** LAN share: a remote command must be a name no head here runs already, and its address one the launch can read.
     *  Said at boot, beside every other finding, never found out as a launch that runs something else. `claude` may
     *  name one (2026-10-25): the wrapped `claude` then launches on the other machine's head. */
    private fun remotes(): List<TopologyFinding> = topology.remote.flatMap { (command, remote) ->
        val taken = "a head here already runs as $command; give this one another name"
            .takeIf { topology.resolveHeadKeys(command).isNotEmpty() }
        val unread = (RemoteAddresses.read(remote.url) as? RemoteAddressRead.Refused)?.why
        val copy = "copy the address `splice share status` prints on the machine that shares it"
        val window = remote.window?.takeIf { it <= 0 }?.let {
            "window $it is not a positive number of tokens; " +
                "`splice remote set $command --window server` gives it the server's"
        }
        listOfNotNull(
            taken?.let { TopologyFinding("remote.$command", it) },
            unread?.let { TopologyFinding("remote.$command.url", "$it; $copy") },
            window?.let { TopologyFinding("remote.$command.window", it) },
        )
    }

    /** LAN share: a relay the first build wrote, which this build no longer runs, said with what replaces it. */
    private fun relays(): List<TopologyFinding> = RetiredRelays.of(topology).map { (key, head) ->
        val command = head.claude.command ?: key
        TopologyFinding(
            "heads.$key",
            "'$command' is the first LAN-share build's relay to another machine, which this build no longer runs; " +
                "`splice remote add` with the address `splice share status` prints there replaces it",
        )
    }

    /** What boot can ask without a runtime: the reasons a head can never have a catalog, whatever is discovered. */
    private fun statics(): List<TopologyFinding> = topology.heads.mapNotNull { (key, head) ->
        HeadCatalogStatics.refusal(head)?.let { why ->
            TopologyFinding("heads.$key.${why.field}", "${why.detail}; correct the value")
        }
    } + HeadFallbacks(topology).routes().mapNotNull { (key, route) ->
        route.staticRefusal()?.let { TopologyFinding("providers.$key", it) }
    } + topology.heads.mapNotNull { (key, head) ->
        val provider = topology.providers[head.provider] ?: return@mapNotNull null
        FirstModelSelection(head.servedOn(provider)).refusal(provider, head.provider in topology.server.upstreams)
            ?.let { TopologyFinding("heads.$key", it) }
    }

    private fun rosters(): List<TopologyFinding> =
        HeadFallbacks(topology).routes().mapNotNull { (key, route) ->
            route.rosterRefusal()?.let { TopologyFinding("providers.$key.model_slots", it) }
        } + topology.heads.mapNotNull { (key, head) ->
            topology.providers[head.provider]?.let { provider ->
                val pooled = head.provider in topology.server.upstreams && !provider.discovery.disabledByExclude
                provider.catalogRefusal(head, discovered.forHead(key), publishedOnly = pooled)?.let { refusal ->
                    val field = if (head.modelSlots.isEmpty()) "models" else "model_slots"
                    TopologyFinding("heads.$key.$field", refusal)
                }
            }
        }

    /** V4-376: an override the daemon would ignore at boot. The daemon's own [ConfigService] is asked
     *  what it ignores ([ConfigService.coerceRejects], the call the boot log and the doctor make), so
     *  the reason is boot's own sentence and no coercion rule is copied here. [Topology.defaults] is the
     *  global layer's free-form table and a head's `overrides` is its own; both are the operator's text.
     *  [stateBase] only satisfies the constructor: nothing here reads state, and an explicit base keeps
     *  the check off the filesystem. */
    private fun knobs(): List<TopologyFinding> {
        val layers = TopologyKnobLayer(topology).layers()
        val ignored = ConfigService(
            StatePaths(baseOverride = stateBase),
            headOverrides = TopologyKnobLayer(topology).configOverrides(),
            perHeadOverrides = layers.own,
            log = LogSink {},
            inheritedOverrides = layers.inherited,
        ).coerceRejects()
        val daemon = daemonKnobs()
        val global = topology.defaults.keys.mapNotNull { key ->
            val canonical = if (key == "perf_collection_enabled") "perfCollectionEnabled" else key
            ignored[canonical]?.takeIf { canonical !in daemon }?.let { TopologyFinding("defaults.$key", it) }
        }
        val fromDaemon = daemon.mapNotNull { (knob, field) ->
            ignored[knob]?.let { TopologyFinding("daemon.$field", it) }
        }
        val perHead = topology.heads.flatMap { (head, config) ->
            config.overrides.keys.mapNotNull { key ->
                ignored["heads.$head.$key"]?.let { TopologyFinding("heads.$head.overrides.$key", it) }
            }
        }
        val perProvider = topology.providers.flatMap { (provider, config) ->
            config.overrides.keys.mapNotNull { key ->
                ignored["$PROVIDER_LAYER_PREFIX$provider.overrides.$key"]?.let {
                    TopologyFinding("providers.$provider.overrides.$key", it)
                }
            }
        }
        return global + fromDaemon + perHead + perProvider
    }

    /** The word-valued [daemon] fields the knob layer copies under a knob's key (TopologyKnobLayer), knob key to TOML
     *  name, for each one the file sets. Set there, it wins over [defaults], so a word coercion refuses is the
     *  [daemon] line's: a typo in show_reasoning, summary or effort refuses boot as one under [defaults] does, rather
     *  than leaving the knob at its default with one log line (config audit, Nov 2026). */
    private fun daemonKnobs(): Map<String, String> = with(topology.daemon) {
        listOfNotNull(
            showReasoning?.let { "showReasoning" to "show_reasoning" },
            summary?.let { "summary" to "summary" },
            effort?.let { "effort" to "effort" },
        ).toMap()
    }
}

/** Claude Code's own command: kept untouched on the user's personal login; Splice runs side-by-side through
 *  [CLAUDE_SPLICE_COMMAND] or `splice launch claude`. */
public const val CLAUDE_COMMAND: String = "claude"

/** Side-by-side CLI shortcut launching Claude Code on Splice's door without wrapping default `claude`. */
public const val CLAUDE_SPLICE_COMMAND: String = "claude-splice"

// why: docs/specs/peer-messaging.md 2.1 caps a peer name at 32 characters, lowercase, starting with a letter, so it is
// a safe file name, a safe envelope attribute and a safe registry name. The peer store registers by it, and boot holds
// `[daemon] reserved_peer_names` to it.
public const val PEER_NAME_PATTERN: String = "^[a-z][a-z0-9-]{1,31}$"
