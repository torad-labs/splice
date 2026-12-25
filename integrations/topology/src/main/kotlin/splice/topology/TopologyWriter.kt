// The structured writer behind PUT /api/topology. It edits splice.toml in place, verifies the result,
// backs the file up first and keeps the lock and write owner-only.
package splice.topology

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.model.ClientModelRows
import splice.core.model.HeadDiscoveredModels
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SystemPromptFileRead
import splice.core.prompt.SystemPromptLayers
import splice.core.topology.AuthCompatibility
import splice.core.topology.DoorChecks
import splice.core.topology.HeadCatalogStatics
import splice.core.topology.HourlyPrices
import splice.core.topology.PEER_NAME_PATTERN
import splice.core.topology.RemoteAddressRead
import splice.core.topology.RemoteAddresses
import splice.core.topology.RetiredRelays
import splice.core.topology.SERVER_LISTEN_OWNER
import splice.core.topology.SHARE_PORT_OWNER
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyWriteResult
import splice.core.topology.UpstreamChecks
import splice.core.topology.catalog.FirstModelSelection
import splice.core.topology.gateway.GatewayMoveChecks
import splice.core.topology.gateway.HeadFallbacks
import splice.core.topology.toml.TomlKeys
import splice.core.topology.validPortRange
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.compaction.CompactionInstructions
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.io.DirectoryListing
import splice.storage.io.FilesListing
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import splice.storage.io.TopologyFileTarget
import splice.topology.toml.TomlPatch
import splice.topology.toml.TomlTextPatch
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat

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

/** splice.toml text to the topology it declares — TopologyLoader.parse in production, the loader the
 *  daemon boots with, so the writer's verdict and the next boot's cannot differ. */
public fun interface TopologyParse {
    public operator fun invoke(text: String): Topology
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
    private val promptReader = SystemPromptFileRead { Files.readString(it) }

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
     *  bad strip pattern refuses boot with every other finding instead of throwing when the head starts. A provider's
     *  prompt is checked on its own table: the gateway builds the provider with it, and would leave it out. */
    private fun prompts(): List<TopologyFinding> {
        val dir = configDir ?: return emptyList()
        val gateway = topology.providers.mapValues { (key, provider) ->
            ServingSelection.Gateway(key, provider, "", "")
        }
        val promptRefusal = { table: String, served: ServingSelection, key: String ->
            val field = if (served.systemPromptFile != null) "system_prompt_file" else "system_prompt"
            refusal {
                served.systemPromptFor(key, dir, readFile = promptReader).resolve()
            }?.let { TopologyFinding("$table.$field", it) }
        }
        // GatewayMoveChecks refuses a provider that sets both keys, so only the others are built here.
        val written = topology.heads.mapNotNull { (key, head) -> promptRefusal(headTable(key), head, key) } +
            gateway.filterValues { it.systemPrompt == null || it.systemPromptFile == null }
                .mapNotNull { (key, served) -> promptRefusal(providerTable(key), served, key) }
        // A strip key the head build would refuse (both set, an unreadable file, no pattern, a bad regex). A provider's
        // serves the gateway and every head on it that sets none, so it is checked on the provider's table.
        val stripRefusal = { table: String, served: ServingSelection, key: String ->
            val field = if (served.systemPromptStripFile != null) "system_prompt_strip_file" else "system_prompt_strip"
            refusal {
                served.systemPromptStripFor(key, dir, readFile = promptReader)?.resolve()
            }?.let { TopologyFinding("$table.$field", it) }
        }
        val strips = topology.heads.mapNotNull { (key, head) -> stripRefusal(headTable(key), head, key) } +
            gateway.mapNotNull { (key, served) -> stripRefusal(providerTable(key), served, key) }
        return written + strips + projectPrompts()
    }

    private fun headTable(key: String): String = "heads.$key"

    private fun providerTable(key: String): String = "providers.$key"

    /** A project's prompt and each it sets for a head, built as a turn in that project layers them. */
    private fun projectPrompts(): List<TopologyFinding> = topology.projects.flatMap { (root, project) ->
        val own =
            refusal { SystemPromptLayers(HeadSystemPrompt(), mapOf(root to project), readFile = promptReader) }
        val perHead = if (own != null) {
            emptyList()
        } else {
            project.heads.keys.mapNotNull { key ->
                refusal {
                    SystemPromptLayers(
                        HeadSystemPrompt(),
                        mapOf(root to project),
                        key,
                        readFile = promptReader,
                    )
                }
                    ?.let { TopologyFinding("projects.$root.heads.$key", it) }
            }
        }
        listOfNotNull(own?.let { TopologyFinding("projects.$root", it) }) + perHead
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
        val ignored = TopologyStatePaths().settings(topology, StatePaths(baseOverride = stateBase), LogSink {})
            .coerceRejects()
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
