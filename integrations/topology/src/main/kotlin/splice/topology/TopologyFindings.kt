// The checks a decoded splice.toml goes through: the ones a start leaves parts out by, the console writer refuses an
// edit with, and `splice add provider` holds a definition to. Split from TopologyWriter.kt on 2026-12-25. A start asks
// what is wrong with a part by itself (own) before what is wrong between two (conflicts).
package splice.topology

import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.config.knobsByKey
import splice.core.model.ClientModelRows
import splice.core.model.HeadDiscoveredModels
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SystemPromptFileRead
import splice.core.prompt.SystemPromptLayers
import splice.core.topology.AuthCompatibility
import splice.core.topology.CONTROL_PLANE_OWNER
import splice.core.topology.DoorChecks
import splice.core.topology.HeadCatalogStatics
import splice.core.topology.HourlyPrices
import splice.core.topology.PEER_NAME_PATTERN
import splice.core.topology.RemoteAddressRead
import splice.core.topology.RemoteAddresses
import splice.core.topology.RetiredRelays
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.UpstreamChecks
import splice.core.topology.catalog.FirstModelSelection
import splice.core.topology.gateway.GatewayMoveChecks
import splice.core.topology.gateway.HeadFallbacks
import splice.core.topology.validPortRange
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.compaction.CompactionInstructions
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

/** The checks the decode does not make but the daemon would trip on: an undeclared provider, a bad or shared port, a
 *  roster that builds no catalog, an override the daemon would ignore. One list, shared by the console writer (which
 *  refuses an edit with it) and a start (which leaves out what it names), so neither can drift from the other. Each
 *  finding names a key path and never a value.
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

    /** What boots and is said, never a finding: a value a 0.6.4 file left on a head that its provider should hold for
     *  the gateway (GatewayMoveChecks), which the gateway serves from the head meanwhile (HeadFallbacks), a pooled
     *  provider's row that a later row of the same model replaces (GatewayProviderRoute.replacedRows), a compaction
     *  file that cannot be read ([configDir] says where a relative one is; null leaves it out), whose rule alone does
     *  nothing, and a reserved peer name no peer could register under, beside which every other name stays reserved. */
    public fun warnings(topology: Topology, configDir: Path? = null): List<TopologyFinding> =
        GatewayMoveChecks(topology).warnings() + HeadFallbacks(topology).routes().values.flatMap { it.replacedRows() } +
            unreadable(topology, configDir) + reserved(topology)

    /** A `file =` of [compaction] that cannot be read, as a running daemon whose file goes unreadable later treats
     *  it. */
    private fun unreadable(topology: Topology, configDir: Path?): List<TopologyFinding> {
        val dir = configDir ?: return emptyList()
        return CompactionInstructions(topology.compaction, dir, log = LogSink { }).unreadable().map { source ->
            val fix = "make the file readable, fix the path (a relative one is under splice.toml's directory), or " +
                "remove the key; this rule does nothing until then"
            TopologyFinding("compaction", "compaction $source; $fix")
        }
    }

    private fun reserved(topology: Topology): List<TopologyFinding> {
        val shape = Regex(PEER_NAME_PATTERN)
        val rule = "an entry is not a peer name, which is a lowercase letter, then 1 to 31 of a-z, 0-9 or -; the " +
            "other entries stay reserved"
        return listOfNotNull(
            TopologyFinding("daemon.reserved_peer_names", rule)
                .takeUnless { topology.daemon.reservedPeerNames.orEmpty().all(shape::matches) },
        )
    }
}

/** The checks the loader does not make at decode time but the daemon would trip on at boot. */
internal class TopologyChecks(
    private val topology: Topology,
    private val discovered: HeadDiscoveredModels = HeadDiscoveredModels { emptyList() },
    private val stateBase: Path,
    private val withRosters: Boolean = false,
    /** The topology's directory, which a head's relative `system_prompt_file` resolves against; null skips the
     *  prompt check, since against any other directory it would refuse a file the daemon reads fine. */
    private val configDir: Path? = null,
) {
    /** A strip pattern the resolver quotes in backticks: the operator's text, which a finding never repeats. */
    private val quotedPattern = Regex("`[^`]*`")
    private val promptReader = SystemPromptFileRead { Files.readString(it) }

    fun findings(): List<TopologyFinding> = own() + conflicts()

    /** What is wrong with one part by itself. */
    fun own(): List<TopologyFinding> =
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
            topology.harnessCatalog.findings + retiredShare()

    /** What is wrong between two parts that are each fine alone, said of the one that gives way. */
    fun conflicts(): List<TopologyFinding> = sharedPorts() + takenCommands() + LaunchProfileChecks(topology).shared()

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

    /** An `update_channel` releases are not published on, which would leave the updater following nothing while the
     *  file looks configured. */
    private fun daemon(): List<TopologyFinding> = listOfNotNull(
        topology.daemon.updateChannel?.takeUnless { it == "stable" || it == "beta" }?.let {
            TopologyFinding("daemon.update_channel", "must be \"stable\" or \"beta\"")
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
        val strips = daemonStrip(dir) +
            topology.heads.mapNotNull { (key, head) -> stripRefusal(headTable(key), head, key) } +
            gateway.mapNotNull { (key, served) -> stripRefusal(providerTable(key), served, key) }
        return written + strips + projectPrompts()
    }

    private fun daemonStrip(dir: Path): List<TopologyFinding> {
        if (topology.daemon.systemPromptStrip == null && topology.daemon.systemPromptStripFile == null) {
            return emptyList()
        }
        val field =
            if (topology.daemon.systemPromptStripFile != null) "system_prompt_strip_file" else "system_prompt_strip"
        return refusal {
            topology.daemon.systemPromptStripFor(dir, readFile = promptReader)?.resolve()
        }?.let { listOf(TopologyFinding("daemon.$field", it)) }.orEmpty()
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

    /** Section 7: the [compaction] table built the way the daemon builds it, so a table its resolver refuses (both
     *  keys, a blank or repeated model, a repeated project) is a finding instead of a throw when the daemon starts. A
     *  `file =` it cannot read disables that rule alone and is a warning (TopologyFindings.warnings). */
    private fun compaction(): List<TopologyFinding> {
        val dir = configDir ?: return emptyList()
        val refused = refusal { CompactionInstructions(topology.compaction, dir, log = LogSink { }) }
        return listOfNotNull(refused?.let { TopologyFinding("compaction", it) })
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

    /** A head whose provider splice.toml does not declare, or whose provider is off, which leaves it nothing to
     *  serve. */
    private fun references(): List<TopologyFinding> = topology.heads
        .filter { (_, head) -> head.provider !in topology.providers }
        .map { (key, head) ->
            val off = topology.switchedOff("providers.${head.provider}")
            val why = off?.let { "its provider ${head.provider} is off: ${it.reason}" }
                ?: "the provider this head names is not declared under [providers]; declare it, or name one that is"
            TopologyFinding("heads.$key.provider", why, off?.line)
        }

    private fun ports(): List<TopologyFinding> {
        val range = "${validPortRange.first}-${validPortRange.last}"
        val invalid = topology.invalidPortHeads().map { (key, port) ->
            TopologyFinding("heads.$key.port", "port $port is outside $range; use a port in that range")
        }
        return invalid
    }

    /** `[share]` in a file from before share mode was removed: said by key path with what replaces it, and left out
     *  of the start. A table that had sharing on names something this machine did, so a restart and an upgrade ask
     *  before they go on without it; one that had it off set nothing. */
    private fun retiredShare(): List<TopologyFinding> = listOfNotNull(
        topology.share?.let { share ->
            val why = if (share.enabled) SHARE_REMOVED else SHARE_REMOVED_UNUSED
            TopologyFinding(SHARE_TABLE, why, inert = !share.enabled)
        },
    )

    /** Each listener whose port another holds. The control port keeps its own, since Splice is found there; then the
     *  heads in file order and the server. */
    private fun sharedPorts(): List<TopologyFinding> = topology.portCollisions().flatMap { (port, owners) ->
        owners.sortedByDescending { it == CONTROL_PLANE_OWNER }.drop(1).map { owner ->
            val at = if (owner in topology.heads) "heads.$owner.port" else owner
            TopologyFinding(at, "port $port is shared by ${owners.joinToString(", ")}; give each its own port")
        }
    }

    /** LAN share: a remote command another command here already has. */
    private fun takenCommands(): List<TopologyFinding> = topology.remote.keys
        .filter { topology.resolveHeadKeys(it).isNotEmpty() }
        .map { TopologyFinding("remote.$it", "a head here already runs as $it; give this one another name") }

    /** LAN share: a remote command's address must be one the launch can read, said at a start beside every other
     *  finding and never found out as a launch that runs something else. `claude` may name one (2026-10-25): the
     *  wrapped `claude` then launches on the other machine's head. */
    private fun remotes(): List<TopologyFinding> = topology.remote.flatMap { (command, remote) ->
        val unread = (RemoteAddresses.read(remote.url) as? RemoteAddressRead.Refused)?.why
        val copy = "copy the address from the machine that serves it"
        val window = remote.window?.takeIf { it <= 0 }?.let {
            "window $it is not a positive number of tokens; " +
                "`splice remote set $command --window server` gives it the server's"
        }
        listOfNotNull(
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
                "`splice remote add` with that machine's server address replaces it",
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
    } + closedRosters()

    /** A roster no discovery can add to is all its route will ever have, so a tier or a row naming no model of it is
     *  found at a start. Left to the build, the route was skipped while `check-config` and `restart` called the file
     *  fine. A tier a head lends its provider is judged on the head, so a wrong one leaves the provider on. */
    private fun closedRosters(): List<TopologyFinding> =
        HeadFallbacks(topology).routes().mapNotNull { (key, route) ->
            route.takeIf {
                topology.providers.getValue(key).modelSlots.isNotEmpty() &&
                    !it.provider.discovery.enabled(it.provider, it.selection)
            }?.rosterRefusal()?.let { TopologyFinding("providers.$key.model_slots", it) }
        } + topology.heads.mapNotNull { (key, head) ->
            val field = if (head.modelSlots.isEmpty()) "models" else "model_slots"
            topology.providers[head.provider]
                ?.takeIf { HeadCatalogStatics.refusal(head) == null && !it.discovery.enabled(it, head) }
                ?.catalogRefusal(head)
                ?.let { TopologyFinding("heads.$key.$field", it) }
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
            ignored[canonical]?.takeIf { canonical !in daemon }?.let { knob("defaults.$key", it, canonical) }
        }
        val fromDaemon = daemon.mapNotNull { (knob, field) ->
            ignored[knob]?.let { TopologyFinding("daemon.$field", it) }
        }
        val perHead = topology.heads.flatMap { (head, config) ->
            config.overrides.keys.mapNotNull { key ->
                ignored["heads.$head.$key"]?.let { knob("heads.$head.overrides.$key", it, key) }
            }
        }
        val perProvider = topology.providers.flatMap { (provider, config) ->
            config.overrides.keys.mapNotNull { key ->
                ignored["$PROVIDER_LAYER_PREFIX$provider.overrides.$key"]?.let {
                    knob("providers.$provider.overrides.$key", it, key)
                }
            }
        }
        return global + fromDaemon + perHead + perProvider
    }

    /** A knob splice does not know, or one it retired, sets nothing. */
    private fun knob(path: String, why: String, key: String) =
        TopologyFinding(path, why, inert = key !in knobsByKey)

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

// What a file that still turns share mode on is told. The other machine's half is said without naming a command, so
// it is true of a key used with `splice login <server> --key-stdin` today and of `splice join` once it is there.
private const val SHARE_REMOVED =
    "share mode is removed, so this machine no longer answers another machine by its address; each of your other " +
        "machines now uses this one's server listener with a device key made here (`splice server key create " +
        "--person <owner> --device <name>`); then remove the [share] table"

private const val SHARE_REMOVED_UNUSED =
    "share mode is removed, and this table had it off, so it sets nothing; remove the [share] table"
