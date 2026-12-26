// NEW: the TOML topology schema (shape proven by spike P0-TOML incl. @SerialName mapping;
// .dev/research/spikes/ktoml.md). Loaded once at daemon start by :app — adding a
// provider or head is an operator action and implies a restart (no hot topology). V4-162: the
// context windows are the one exception, re-read while the daemon runs (see withoutWindows).
// 2026-08-16 (HD-M8): the file's top-level functions were relocated without changing any body.
// The extensions on types THIS file owns became members of those types, so `provider.catalogFor(...)`
// and `topology.configOverrides()` read exactly as before; the three operator-facing diagnostics
// became members of TopologyMessages; effectiveApiKeyEnv became a member of AuthConfig, which is
// the type it interrogates.
// 2026-08-17 (HD-20): the last MEMBER extension here — `DaemonConfig.putFoldOverrides`, declared
// inside Topology — moved down onto DaemonConfig itself, the type it always read. Same body, same
// name, byte-identical call site.
// 2026-08-18 (HD-25): three passengers left this file, no schema type was shredded. QuirksConfig +
// ToolSurfaceConfig -> QuirksConfig.kt (nothing here ever read a quirk); TopologyMessages + the port
// range -> TopologyMessages.kt (no call site holds a Topology); configOverrides +
// putLegacyProviderOverrides + putFoldOverrides -> TopologyKnobLayer.kt (the one place this package
// hardcoded splice.core.config's key vocabulary). What STAYS is the schema graph and its invariants:
// Topology with the four pure folds over `heads` (three of them asserting uniqueness across it), and
// ProviderConfig/HeadConfig/AuthConfig/Dialect, which carry the referential-integrity invariant that
// HeadConfig.provider is a key into Topology.providers.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import splice.core.GATEWAY_VERSION
import splice.core.capability.Capability
import splice.core.client.SPLICE_CLIENT_HEADER
import splice.core.client.SPLICE_WRAPPER_HEADER
import splice.core.compaction.CompactionConfig
import splice.core.config.Knob
import splice.core.harness.HarnessCatalog
import splice.core.harness.HarnessConfig
import splice.core.mode.ModeSetting
import splice.core.model.ClientModelPolicy
import splice.core.model.DiscoveredModel
import splice.core.model.ExtraWindow
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.model.ModelTierSuffix
import splice.core.model.PublishedRates
import splice.core.model.WindowRule
import splice.core.prompt.SystemPromptMode
import splice.core.topology.catalog.FIRST_PUBLISHED_MODEL
import splice.core.topology.catalog.FirstModelSelection
import splice.core.topology.catalog.PoolCatalogRows
import splice.core.topology.catalog.ProviderCatalogWindows
import splice.core.topology.desktop.DesktopConfig
import splice.core.topology.telemetry.TelemetryConfig
import splice.core.util.TopologySlotsFailure

@Serializable
public data class Topology(
    val daemon: DaemonConfig = DaemonConfig(),
    val telemetry: TelemetryConfig = TelemetryConfig(),
    val claude: ClaudeSharingDefaults = ClaudeSharingDefaults(),
    val compaction: CompactionConfig = CompactionConfig(),
    val defaults: Map<String, String> = emptyMap(),
    val providers: Map<String, ProviderConfig> = emptyMap(),
    val heads: Map<String, HeadConfig> = emptyMap(),
    /** V4-124: per-repo standing prompts, keyed by the project root path. Absent = today's bytes. */
    val projects: Map<String, ProjectConfig> = emptyMap(),
    /** LAN share (docs/specs/lan-share.md): this machine's heads offered to the person's other machines. */
    val share: ShareConfig = ShareConfig(),
    /** LAN share: commands another machine's splice serves, by the command each runs as here. */
    val remote: Map<String, RemoteConfig> = emptyMap(),
    /** Server mode (docs/specs/server-mode.md): this machine as a team's front door, answering only keys. */
    val server: ServerConfig = ServerConfig(),
    /** custom-provider (issue #680): the door's own settings, today its named commands. */
    val door: DoorConfig = DoorConfig(),
    /** Terminal launch profiles (issue #791): the Claude folders `splice launch claude --profile <name>` runs in. */
    val launch: LaunchConfig = LaunchConfig(),
    /** Local additions to the shipped harness catalog. The topology editor preserves these as written. */
    val harnesses: Map<String, HarnessConfig> = emptyMap(),
    @Transient val extensions: TopologyExtensions = TopologyExtensions(),
) {
    public val harnessCatalog: HarnessCatalog get() = HarnessCatalog(harnesses)

    public val capabilities: List<Capability> get() = extensions.capabilities

    public val modes: Map<String, ModeSetting> get() = extensions.modes

    /** `[desktop]`: the Code-tab windows splice scales Claude Desktop's app-mode counts to (DesktopConfig). */
    public val desktop: DesktopConfig get() = extensions.desktop

    /** What this splice started without: the parts and settings of splice.toml it could not use, each with its
     *  reason. */
    public val off: List<SwitchedOff> get() = extensions.off

    /** The part named [part] when it is off or left out. */
    public fun switchedOff(part: String): SwitchedOff? = off.firstOrNull { it.part == part }

    /** The heads that are off, each a whole table. */
    public val offHeads: List<SwitchedOff> get() = off.filter { it.part.startsWith("heads.") && it.names.isNotEmpty() }

    /** The providers that are off, by their key. */
    public val offProviders: Map<String, SwitchedOff>
        get() = off.filter { it.part.startsWith("providers.") && it.names.isNotEmpty() }
            .associateBy { it.part.removePrefix("providers.") }

    /** Whether splice.toml declares the provider [key], one that is off included: a reference to an off provider is no
     *  mistake of whatever names it. */
    public fun declaresProvider(key: String): Boolean = key in providers || key in offProviders

    /** Why [name] cannot be used, when it is a provider, a head, a command or a part (`launch.profiles.<name>`) that is
     *  off, or a door command on a provider that is; null for a name that serves and for one splice.toml never held. */
    public fun offReason(name: String): String? {
        val part = off.firstOrNull { !it.setting && (name in it.names || name == it.part) }
        return part?.because() ?: door.commands[name]?.providerKey(heads)?.let { provider ->
            switchedOff("providers.$provider")?.let { "its provider $provider is off: ${it.because()}" }
        }
    }

    /** Resolve a user-supplied head name — the topology key or the installed wrapper command
     *  (starter: head `openrouter`, command `claude-openrouter`) — to matching topology keys. A topology-KEY
     *  match is exact and wins as the sole result; otherwise ALL heads whose wrapper command equals
     *  the name (a misconfigured topology can share one command across several heads). */
    public fun resolveHeadKeys(name: String): List<String> {
        if (name in heads) return listOf(name)
        return heads.entries.filter { (key, head) -> (head.claude.command ?: key) == name }.map { it.key }
    }

    /** The single topology key for [name], or null when unknown OR ambiguous (several heads share
     *  the wrapper command). Callers that must tell those apart use [resolveHeadKeys]. */
    public fun resolveHeadKey(name: String): String? = resolveHeadKeys(name).singleOrNull()

    /** The heads whose provider speaks [dialect]. */
    public fun headsSpeaking(dialect: Dialect): Set<String> =
        heads.filterValues { providers[it.provider]?.dialect == dialect }.keys

    /** LAN share: the remote commands splice links to its launch shim, every one but `claude`. That name is Claude
     *  Code's own link, which its updater re-points and splice's wrap points at the shim: a `[remote.claude]` is
     *  reached through the wrapped `claude`, and nothing that links or unlinks a remote command touches it. */
    public val remoteLinks: Set<String> get() = remote.keys - CLAUDE_COMMAND

    /** JW-13: ports mapped to the >1 heads that share them — the port analogue of the
     *  wrapper-command collision install already validates. A copy-pasted [heads.X] with an
     *  unchanged port otherwise surfaces only as an opaque per-head "Address already in use". */

    /** V4-109: the CONTROL PLANE is a listener too, and it was invisible to this check — a head
     *  declaring the daemon's own port was reported as clean, then the two fought over the bind at
     *  start. [DaemonConfig.controlPort] is folded in under a name that cannot be mistaken for a
     *  head key.
     *
     *  The EFFECTIVE port, not just the declared one: an absent `control_port` still yields a real
     *  listener on the knob's default, so a head on that number collides in practice. What this
     *  cannot see is a port pinned later by env (`SPLICE_CONTROL_PORT`) or by state config.json —
     *  this is a pure function of the topology and deliberately reads no environment; an operator
     *  who moves the control port onto a head's number at runtime gets the bind failure, which is
     *  the same behaviour as before this check existed. */
    public fun portCollisions(): Map<Int, List<String>> {
        val controlPort = daemon.controlPort ?: Knob.CONTROL_PORT.count().toInt()
        // LAN share's listener holds its port only while sharing is on.
        val sharing = listOfNotNull((share.port to SHARE_PORT_OWNER).takeIf { share.enabled })
        // Server mode's listener holds its port on whichever address it names.
        val serving = listOfNotNull(server.address?.let { it.port to SERVER_LISTEN_OWNER })
        val declared = heads.entries.map { it.value.port to it.key } + (controlPort to CONTROL_PLANE_OWNER) + sharing +
            serving
        return declared.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }
    }

    /** CTL-005: heads whose port is outside the valid TCP range — 0, negative, or > 65535 all
     *  parse fine as an Int and otherwise surface only at bind time, as an opaque error that
     *  never names the offending [heads.X] entry. Same idiom as [portCollisions]. */
    public fun invalidPortHeads(): Map<String, Int> =
        heads.filterValues { it.port !in validPortRange }.mapValues { it.value.port }

    /** V4-162: this topology with every context window taken out, which is the comparison that
     *  decides whether an edit to splice.toml needs a restart. Two files that differ only in windows
     *  (or only in comments, which never reach this type) compare EQUAL here, and the running daemon
     *  applies their windows live; any other difference is a restart. */
    public fun withoutWindows(): Topology = copy(
        providers = providers.mapValues { (_, provider) -> provider.withoutWindows() },
        heads = heads.mapValues { (_, head) -> head.copy(contextWindow = null) },
    )

    /** This topology with each provider that lists upstreams and no `base_url` reading its first upstream's as its
     *  own, so everything that asks a provider where it is (its model list, its local-runtime probe, its price card)
     *  asks a server of the pool. The loader applies it to every file it decodes. */
    public fun withPoolBases(): Topology = copy(
        providers = providers.mapValues { (_, provider) ->
            val first = provider.upstreams.firstOrNull()?.url
            if (provider.baseUrl.isBlank() && first != null) provider.copy(baseUrl = first) else provider
        },
    )

    /** This topology without every key the running daemon re-reads live: the context windows, and since Oct 12 the
     *  [compaction] table (§7, the console edits it) and `[daemon] mcp_share` (MCP hub step 3: the sharing choice
     *  applies to new connections, never after a restart), and since Oct 13 `[daemon] update_channel` and `auto_update`,
     *  which the daemon's updater reads from the file at each check. Two files equal here differ only in what a running daemon
     *  already applies, so the edit needs no restart and the daemon runs the newer one. What is off is not compared:
     *  its line numbers move with any edit above them. */
    public fun withoutLiveKeys(): Topology =
        withoutWindows().copy(
            compaction = CompactionConfig(),
            daemon = daemon.copy(mcpShare = null, updateChannel = null, autoUpdate = null),
            extensions = extensions.copy(off = emptyList()),
        )
}

@Serializable
public data class DaemonConfig(
    // Nullable: an ABSENT control_port defers to env/state/knob default. A non-null default here
    // made SPLICE_CONTROL_PORT dead and let /api/config report a port nothing listens on
    // (audit 2026-07-18).
    @SerialName("control_port") val controlPort: Int? = null,
    @SerialName("state_dir") val stateDir: String? = null,
    // Reasoning display — edit these in ~/.config/splice/splice.toml (no code change).
    // Precedence: env > state config.json > [daemon] / [defaults] TOML > knob defaults.
    @SerialName("show_reasoning") val showReasoning: String? = null,
    val summary: String? = null,
    val effort: String? = null,
    @SerialName("replay_reasoning") val replayReasoning: Boolean? = null,
    @SerialName("mirror_reasoning") val mirrorReasoning: Boolean? = null,
    // Shared MCP hosting (v0.4.0, FEATURES.md §8). Nullable so an ABSENT key means "on" at the
    // wiring site without a literal default here that the knob layer would then have to know.
    @SerialName("mcp_hosting") val mcpHosting: Boolean? = null,
    @SerialName("mcp_hosting_exclude") val mcpHostingExclude: List<String>? = null,
    // MCP hub step 3: the setup answer, share MCP servers between sessions or start one copy per session. Absent reads
    // as shared. Read live (TopologyWindows), so a change applies to the next connection.
    @SerialName("mcp_share") val mcpShare: Boolean? = null,
    // Auto-update (Oct 13): which releases this install follows, "stable" (absent) or "beta", and whether the
    // daemon installs a newer one itself. Absent auto_update reads as off. Read live by the daemon's updater.
    @SerialName("update_channel") val updateChannel: String? = null,
    @SerialName("auto_update") val autoUpdate: Boolean? = null,
    // Nov 12, 2026: whether the daemon fetches the price table from the project's main branch once an hour
    // (PriceRefresh). Absent reads as on; false leaves the table in the build, or the last one fetched, in use.
    // Read live at each look.
    @SerialName("refresh_prices") val refreshPrices: Boolean? = null,
    // Nov 12, 2026: the operator's own program for what cannot wait for the console, such as a command down to the last
    // login that can serve its sessions, so a person with resets to spend is told when the last account is close to its
    // limit and can call a reset. The program and its arguments, run with no shell, the message on its standard input.
    // Set in this file and nowhere else: it names a program the daemon runs, so no route or console page writes it.
    @SerialName("alert_command") val alertCommand: List<String>? = null,
    // Peer names no peer may register, on top of the built-in ones (docs/peers.md): an inbox or a role of the
    // operator's own setup that a peer must not be able to pose as. Each is a peer name ([PEER_NAME_PATTERN]).
    // Read when the daemon boots.
    @SerialName("reserved_peer_names") val reservedPeerNames: List<String>? = null,
    // desktop-antigravity: whether the daemon asks Google's `agy` for its models when it boots, so Claude Desktop
    // offers Antigravity's models (Chat and the Code tab). Absent reads as on, as before the key existed, and an agy
    // that is not installed is simply not served; false never runs agy and leaves Antigravity out of Desktop's lists.
    // Read when the daemon boots.
    val antigravity: Boolean? = null,
    // Whether Claude Code sessions on this daemon's door, in Desktop and in a terminal, run GPT's scripts themselves,
    // through a mod splice loads into them. Absent reads as on; false, and in every other client, splice carries each
    // script's calls across the session's requests. Read when the daemon boots, and as Desktop's launcher is laid.
    @SerialName("client_scripts") val clientScripts: Boolean? = null,
)

@Serializable
public data class ProviderConfig(
    val dialect: Dialect,
    /** Where the provider is reached. A provider that lists [upstreams] instead writes none, and reads here as its
     *  first upstream's ([Topology.withPoolBases]), which is where its models are listed and probed. */
    @SerialName("base_url") val baseUrl: String = "",
    val auth: AuthConfig,
    val quirks: QuirksConfig = QuirksConfig(),
    /** Static vendor headers every upstream request carries (e.g. `anthropic-version`). Operator-
     *  owned and pure TOML, so an anthropic-compatible vendor needs no provider code at all. On a
     *  head that forwards the client's own headers, a forwarded value WINS over these defaults. */
    @SerialName("extra_headers") val extraHeaders: Map<String, String> = emptyMap(),
    /** Headers a caller sends that ride on to this provider, by exact name ([ForwardHeaders]). Empty = none. */
    @SerialName("forward_headers") val forwardHeaders: List<String> = emptyList(),
    /** True = every request to this provider carries a Via line naming splice and its version ([SPLICE_VIA]). Off by
     *  default, so a provider sees nothing of splice unless its table asks. */
    @SerialName("send_version") val sendVersion: Boolean = false,
    val models: List<ModelEntry> = emptyList(),
    @SerialName("extra_windows") val extraWindows: List<ExtraWindow> = emptyList(),
    @SerialName("window_rules") val windowRules: List<WindowRule> = emptyList(),
    @SerialName("default_context_window") val defaultContextWindow: Long = 0,
    /** v0.4.0 (FEATURES.md §10): a user-managed local runtime (Ollama, LM Studio, vLLM) on the
     *  openai-chat dialect. Absent = auto: an openai-chat provider on a loopback base_url is local. */
    val local: Boolean? = null,
    /** 2026-09-22: where this provider publishes its model list, when that is not where its dialect
     *  says ([rosterUrl]). Read by the daemon at start, to discover the models its heads
     *  offer, and by `splice models` — never by a turn. It exists so the one vendor whose list sits
     *  off its own base_url (DeepSeek serves `/models` at the API root while splice dials its
     *  `/anthropic` base) needs no entry in a per-vendor table: a hardcoded vendor table is precisely
     *  the hand-authored list discovery exists to retire. */
    @SerialName("models_url") val modelsUrl: String? = null,
    /** 2026-09-22: which of the models this provider's endpoint publishes join its heads' pickers
     *  beyond the [models] declared here. Absent = every published model that can run a turn. */
    val discovery: ModelDiscoveryConfig = ModelDiscoveryConfig(),
    /** Server mode (docs/specs/server-mode.md, F4): the servers this provider is, in place of one [baseUrl]. Each is
     *  health-checked and a turn goes to a healthy one with the least in flight. Empty = the one [baseUrl]. */
    val upstreams: List<UpstreamConfig> = emptyList(),
    /** The seconds between health checks of each of [upstreams]. */
    @SerialName("health_seconds") val healthSeconds: Int = DEFAULT_HEALTH_SECONDS,
    /** Server mode (docs/specs/server-mode.md, F10): what this provider costs an hour in USD, for a box rented by the
     *  hour whatever its traffic. A usage report meters it over the hours the host was up in its window. Absent =
     *  priced by the token alone. */
    @Serializable(with = TomlDollars::class) @SerialName("hourly_usd") val hourlyUsd: Double? = null,
    /** custom-provider (issue #680): whether this provider's heads are in the door's /model. Absent = the door's own
     *  rule; a head's own `picker` wins over this. */
    val picker: Boolean? = null,
    /** custom-provider: a PEM bundle this provider's server is trusted by, on top of Java's roots and the OS store. `~`
     *  expands; a relative path is under splice.toml's folder ([ProviderCaFile]). */
    @SerialName("ca_file") val caFile: String? = null,
    /** custom-provider: "whole" shows this provider's own error words as it wrote them; "filtered" (absent) keeps
     *  splice's filter. Read as a string and checked ([CustomProviderChecks]), so one bad value hides nothing. */
    @SerialName("error_messages") val errorMessages: String? = null,
    /** custom-provider: where this provider reports the window it serves, read when the daemon starts. */
    @SerialName("served_window") val servedWindow: ServedWindowConfig? = null,
    /** gateway-no-heads: the model a session that names none runs on when the gateway serves this provider with no
     *  head. Absent = this provider's first declared model, or its first discovered one with none declared.
     *  `@first` instead selects the first currently published usable model, with no default while none is known. */
    @SerialName("pinned_model") val pinnedModel: String? = null,
    /** gateway-no-heads: which model an Anthropic tier (opus, sonnet, haiku, fable) runs on when the gateway serves
     *  this provider with no head. Mirrors HeadConfig.modelSlots; absent = no tier map, so a tier runs the session's
     *  current model. [ModelEntry] carries no slot of its own, so the COMPETING check HeadConfig.init runs does not
     *  apply here. */
    @SerialName("model_slots") val modelSlots: Map<String, String> = emptyMap(),
    /** gateway-no-heads: the window the gateway serves this provider at, as a head's `context_window` is for its head. Absent
     *  = the provider's own default and each row's declared window. */
    @SerialName("context_window") val contextWindow: Long? = null,
    /** gateway-no-heads: the standing instructions the gateway places on every turn it serves on this provider, as a head's
     *  `system_prompt`, `system_prompt_file` and `system_prompt_mode` are for its head: inline text or a file, never
     *  both, and the mode that picks the seam (`append` by default). Absent = what splice ships for the provider. */
    @SerialName("system_prompt") val systemPrompt: String? = null,
    @SerialName("system_prompt_file") val systemPromptFile: String? = null,
    @SerialName("system_prompt_mode") val systemPromptMode: SystemPromptMode? = null,
    /** A strip pattern list (inline, or a file, never both) the gateway and every head on this provider apply BEFORE
     *  the standing prompt above, so the provider can delete paragraphs from the client's field and still append its
     *  own text or the shipped one (HeadConfig.systemPromptStripFor). A head that sets its own pair wins. */
    @SerialName("system_prompt_strip") val systemPromptStrip: String? = null,
    @SerialName("system_prompt_strip_file") val systemPromptStripFile: String? = null,
    /** gateway-no-heads: knobs the gateway reads for this provider, as a head's `[heads.KEY.overrides]` are read for its head
     *  (upstreamTimeoutMs and the like). A head on this provider takes them beneath its own, so one value written here
     *  serves every head on it. Each key is checked at `providers.KEY.overrides` by the knobs the daemon knows. */
    val overrides: Map<String, String> = emptyMap(),
) {
    /** Whether this provider is a local runtime: what the operator said, else the loopback rule. */
    public val isLocal: Boolean
        get() = local ?: LocalProviderRule().isLocalByDefault(dialect, baseUrl)

    /** Whose machine runs this provider, as the operator wrote it under [discovery] (`family = "vast"`), else null. */
    public val family: String? get() = discovery.family

    /** Where this provider publishes its model list: [modelsUrl] when one is set, else its dialect's own place.
     *  One derivation for `splice models`, the roster cache and `splice add`. The Codex backend (`chatgpt-oauth`)
     *  lists with a client_version query, because it answers HTTP 400 without one and filters rows by it; splice is
     *  the client and claims every model the account may use ([CODEX_LIST_CLIENT_VERSION]). */
    public val rosterUrl: String
        get() {
            modelsUrl?.takeIf { it.isNotBlank() }?.let { return it }
            val base = baseUrl.trimEnd('/')
            return when {
                dialect == Dialect.ANTHROPIC_PASSTHROUGH -> "$base/v1/models"
                dialect == Dialect.OPENAI_RESPONSES && auth.kind == AuthKind.ChatgptOAuth.wire ->
                    "$base/models?client_version=$CODEX_LIST_CLIENT_VERSION"
                else -> "$base/models"
            }
        }

    /**
     * [extraHeaders] with TOML key quoting removed — THE accessor every consumer must use.
     *
     * `extra_headers = { "anthropic-version" = "..." }` is valid TOML and the natural thing to
     * write (a header name contains a dash), but ktoml hands back the key WITH its quote
     * characters, which would put a literally malformed name on the wire. Bare keys parse clean;
     * both forms must behave identically, so the quotes are stripped here rather than in each
     * consumer. Header names never legitimately contain a double quote.
     */
    init {
        if (auth.kind == AuthKind.Client.wire) {
            val credential = extraHeaders.keys.any { raw ->
                val header = raw.trim('"')
                header.equals("Authorization", ignoreCase = true) || header.equals("x-api-key", ignoreCase = true)
            }
            if (credential) {
                throw TopologyRuleViolation(
                    "extra_headers",
                    "client auth cannot configure Authorization or x-api-key in extra_headers",
                )
            }
        }
        if (quirks.codeMode == true && !codeModeShape) throw TopologyRuleViolation("code_mode", codeModeRefusal())
        if (quirks.codeModeModels?.let { it.isEmpty() || it.any(String::isBlank) } == true) {
            throw TopologyRuleViolation(
                "code_mode_models",
                "code_mode_models must list at least one non-blank model id",
            )
        }
        val slots = modelSlots.keys.map { it.trim('"', '\'').lowercase() }
        if (slots.any { it !in headModelSlots }) throw TopologySlotsFailure(TopologySlotsFailure.Problem.UNKNOWN)
        if (slots.distinct().size != slots.size) throw TopologySlotsFailure(TopologySlotsFailure.Problem.DUPLICATE)
        if (modelSlots.values.any(String::isBlank)) throw TopologySlotsFailure(TopologySlotsFailure.Problem.BLANK_ID)
    }

    /** gateway-no-heads: the tier-to-id map a headless gateway turn consumes, mirroring HeadConfig.tierModels(). */
    public val tierModels: Map<String, String>
        get() = modelSlots.entries.associate { (slot, id) -> slot.trim('"', '\'').lowercase() to id }

    /** True when this provider's auth kind declares code mode on this dialect in the registry. */
    private val codeModeShape: Boolean
        get() = AuthKindRegistry.from(auth.kind)?.codeModeDialect == dialect

    /** Code mode graduated in 0.4.0 (2026-09-13): ON by default for the registry shape,
     *  `code_mode = false` still turns it off, and every other provider shape stays off. */
    public val codeModeEnabled: Boolean
        get() = quirks.codeModeEnabled(codeModeShape)

    private fun codeModeRefusal(): String {
        val named = AuthKindRegistry.knownKinds()
            .filter { it.codeModeDialect != null }
            .joinToString("; ") { kind ->
                val dialectName = DialectWires.name(checkNotNull(kind.codeModeDialect))
                "auth.kind = '${kind.wire}' and dialect = '$dialectName'"
            }
        return "code_mode is only supported with $named"
    }

    /** Every header this table sets on each request: the Via line when [sendVersion] is on, then [extraHeaders] with
     *  key quoting removed, so a Via written in extra_headers is the one that rides. */
    public val staticHeaders: Map<String, String>
        get() = via + extraHeaders.mapKeys { (key, _) -> key.trim('"') }

    /** [forwardHeaders] as the list a head forwards from. custom-provider (cp-identity): with [sendVersion] the
     *  session's wrapper header rides too ([SPLICE_WRAPPER_HEADER]); without it that header never does, whatever the
     *  list names. */
    public val forwarded: ForwardHeaders
        get() = ForwardHeaders(
            forwardHeaders.filterNot { it.trim().equals(SPLICE_WRAPPER_HEADER, ignoreCase = true) } +
                listOfNotNull(SPLICE_WRAPPER_HEADER.takeIf { sendVersion }),
        )

    /** What [sendVersion] adds, or nothing: the Via line, and (cp-identity) splice's version as the client header sends
     *  it to a splice server, so a gateway can turn away an outdated client in words of its own. */
    private val via: Map<String, String>
        get() = if (sendVersion) mapOf("Via" to SPLICE_VIA, SPLICE_CLIENT_HEADER to GATEWAY_VERSION) else emptyMap()

    /** V4-162: this provider without its windows (see [Topology.withoutWindows]). extra_windows and
     *  window_rules declare windows and nothing else, so they are dropped whole: a row added to or
     *  removed from either is a window edit too. */
    public fun withoutWindows(): ProviderConfig = copy(
        models = models.map { it.copy(contextWindow = 0) },
        extraWindows = emptyList(),
        windowRules = emptyList(),
        defaultContextWindow = 0,
    )

    /** An authored window, excluding the synthesized fallback. Picker spellings share an upstream id. */
    public fun declaredWindowFor(id: String, headWindow: Long? = null): Long? {
        val bare = ModelTierSuffix.strip(id)
        return headWindow?.takeIf { it > 0 }
            ?: models.firstOrNull { it.id == id }?.contextWindow
            ?: models.filter { ModelTierSuffix.strip(it.id) == bare }.maxOfOrNull { it.contextWindow }
            ?: extraWindows.firstOrNull { ModelTierSuffix.strip(it.id) == bare }?.contextWindow
            ?: windowRules.firstOrNull { bare.startsWith(it.prefix) }?.contextWindow
            ?: defaultContextWindow.takeIf { it > 0 }
    }

    /** A catalog is the JOIN of this provider's models with the head's [HeadConfig.discoveryPrefix]
     *  — which is why it lives on the provider and takes the head, and why the two types stay in one
     *  file. A non-empty [HeadConfig.models] is an ordered per-head allowlist; an absent list preserves
     *  the provider-wide surface for older topologies. [contextWindowOverride] wins over the declared
     *  per-head window and, when positive, replaces the window on every selected entry.
     *
     *  2026-09-22: [discovered] is what the provider's list endpoint published at daemon start. The
     *  provider's surface is its declared rows, then every published model no declared row already
     *  covers ([rosterWith]); an allowlist may name either kind. For an authoritative pool, [publishedOnly] makes
     *  the current publication the only source of membership, including when no model is ready. */
    public fun catalogFor(
        head: ServingSelection,
        contextWindowOverride: Long? = null,
        discovered: List<DiscoveredModel> = emptyList(),
        liveDiscovered: List<DiscoveredModel> = discovered,
        publishedOnly: Boolean = false,
    ): ModelCatalog {
        val pool = if (publishedOnly) PoolCatalogRows(this, head, liveDiscovered) else null
        val refusal = catalogRefusal(head, discovered, publishedOnly)
        require(refusal == null) { refusal.orEmpty() }
        val offered = pool?.entries() ?: rowsFor(head, discovered)
        val facts = if (publishedOnly) liveDiscovered else discovered
        val selectedModels = withListedFacts(withHeadRates(offered, head.rates), facts)
        val window = contextWindowOverride?.takeIf { it > 0 } ?: head.contextWindow
        val resolved = FirstModelSelection(head).resolve(discovery, liveDiscovered, selectedModels)
        val selection = pool?.resolve(resolved) ?: resolved
        val catalogWindows = ProviderCatalogWindows(this)
        return ModelCatalog(
            // The pinned row's window IS the launch env, so the catalog needs it to know what the
            // client believes about every OTHER row (ModelCatalog.clientContextWindowFor).
            pinnedModel = selection.pinnedModel,
            discoveryPrefix = head.discoveryPrefix,
            models = if (window == null) {
                selectedModels
            } else {
                selectedModels.map { it.copy(contextWindow = headWindow(it, window, facts)) }
            },
            defaultContextWindow = catalogWindows.default(window, selectedModels),
            windows = catalogWindows.at(window, facts),
            client = ClientModelPolicy(
                tierModels = selection.tiers,
                open = clientPicksModels && !publishedOnly,
                firstModel = selection.policy,
                publishedOnly = publishedOnly,
                dynamicRoster = head is ServingSelection.Gateway,
                readable = head.claude.readable?.takeIf { it.prefix.isNotEmpty() },
            ),
            // A head whose client picks its own models takes a turn on an id no row names (this provider
            // accepts it, [clientPicksModels]), and splice ships that id's published card: the catalog
            // carries the host so the pricer can read it (TurnPrice.ratesFor).
            vendorBaseUrl = baseUrl,
        )
    }

    /** Why [head] has no catalog on this provider, in the words an operator reads, or null when [catalogFor] builds
     *  one. The same decisions [catalogFor] takes, asked as a value: a writer that validates a topology names the
     *  refusal itself and catches nothing. */
    public fun catalogRefusal(
        head: ServingSelection,
        discovered: List<DiscoveredModel> = emptyList(),
        publishedOnly: Boolean = false,
    ): String? {
        val statics = HeadCatalogStatics.refusal(head)?.detail
        if (publishedOnly) return statics ?: HeadModels(this).publishedRefusal(head)
        val needsRows = head is HeadConfig && !clientPicksModels && !head.selectsFirstModel
        return when (val roster = HeadModels(this).select(head, rosterWith(discovered, head))) {
            is HeadModels.Roster.Refused -> roster.detail
            is HeadModels.Roster.Rows ->
                statics ?: "a catalog needs at least one picker model".takeIf { needsRows && roster.entries.isEmpty() }
        }
    }

    /** The rows [modelsFor] selected, once [catalogRefusal] has found no reason against them. */
    private fun rowsFor(head: ServingSelection, discovered: List<DiscoveredModel>): List<ModelEntry> =
        when (val roster = HeadModels(this).select(head, rosterWith(discovered, head))) {
            is HeadModels.Roster.Rows -> roster.entries
            is HeadModels.Roster.Refused -> emptyList()
        }

    /** Folds a head's own card over the provider entries it names (V4-37).
     *
     *  An OVERRIDE, never a replacement roster: an id the head does not name keeps the provider's
     *  rates untouched, so declaring one tier's markup cannot silently strip the card from every
     *  other model on the head. A null map is the no-op that keeps every existing topology
     *  byte-identical — the whole point of NEVER-BELOW-STATUS-QUO. */
    private fun withHeadRates(entries: List<ModelEntry>, rates: Map<String, ModelRates>?): List<ModelEntry> {
        if (rates == null) return entries
        return entries.map { entry -> rates[entry.id]?.let { rate -> entry.copy(rates = rate) } ?: entry }
    }

    /** V4-438: a row with no card of its own takes the one the provider LISTS for its model, under the bare
     *  id or any alias, so a model an operator added by id is priced like one splice.toml carries. Last in
     *  the order head, row, listing: a card somebody wrote is never replaced by one an endpoint published,
     *  and a model the endpoint lists no price for takes the vendor's published list price splice ships
     *  ([PublishedRates], Oct 10, 2026), else keeps null, which every reader renders as "no rate card".
     *  The listed serve ceiling is retained independently of the declared compaction window. */
    private fun withListedFacts(entries: List<ModelEntry>, discovered: List<DiscoveredModel>): List<ModelEntry> {
        val listed = HashMap<String, DiscoveredModel>()
        for (model in discovered) {
            for (spelling in model.spellings) listed.putIfAbsent(spelling, model)
        }
        return entries.map { entry ->
            val model = listed[ModelTierSuffix.strip(entry.id)]
            val ceiling = model?.maxContextWindow?.takeIf { it > 0 } ?: model?.contextWindow?.takeIf { it > 0 }
            val window = if (isLocal) {
                ProviderWindowCaps(this).localListedWindow(entry, model)
            } else {
                entry.contextWindow
            }
            val rates = entry.rates ?: model?.rates ?: PublishedRates.of(baseUrl, entry.id)
            entry.copy(contextWindow = window, rates = rates, maxContextWindow = ceiling, listed = model)
        }
    }

    /** The declared rows, then each [discovered] model that no declared row covers under any of its
     *  spellings (a `[1m]` row covers its bare id, an alias row covers the model it aliases) and that
     *  [discovery] admits, in the endpoint's order. A declared row always wins its model: its window,
     *  label, rates and place carry decisions no endpoint can supply. */
    private fun rosterWith(discovered: List<DiscoveredModel>, head: ServingSelection): List<ModelEntry> {
        // Declared-only local providers still use their window metadata without adding new picker rows.
        if (!discovery.enabled(this, head)) return models
        val extra = undeclared(discovered)
            .filter { discovery.admits(it.id) }
            .map { ModelEntry(id = it.id, label = it.label, contextWindow = windowFor(it), discovered = true) }
        return models + extra
    }

    /** The [discovered] models no declared row covers, once each, before [discovery] filters them —
     *  the models that filter decides about, which is how daemon.log counts what it kept out. */
    public fun undeclared(discovered: List<DiscoveredModel>): List<DiscoveredModel> {
        val covered = models.mapTo(HashSet()) { ModelTierSuffix.strip(it.id) }
        return discovered
            .filter { model -> model.id.isNotBlank() && model.spellings.none { it in covered } }
            .distinctBy { it.id }
    }

    /** A discovered row's window: what the operator declared for that exact id ([extraWindows]), else
     *  what the endpoint publishes — the model's real ceiling, the fact discovery exists to learn —
     *  else the provider's prefix rules and default, else the floor every undeclared window uses. */
    private fun windowFor(model: DiscoveredModel): Long =
        extraWindows.firstOrNull { it.id == model.id }?.contextWindow
            ?: model.contextWindow?.takeIf { it > 0 }
            ?: windowRules.firstOrNull { model.id.startsWith(it.prefix) }?.contextWindow
            ?: defaultContextWindow.takeIf { it > 0 }
            ?: DEFAULT_WINDOW_FLOOR

    /** The pinned model's own row, windowed like any undeclared id. Not a discovered row: the
     *  operator named it, so it is the head's tier model too. */
    internal fun pinnedOnly(id: String): ModelEntry =
        ModelEntry(id = id, contextWindow = windowFor(DiscoveredModel(id)))

    /** A provider that forwards the client's own Claude login: Claude Code picks the models, from its own
     *  picker, so a head on it authors no model list and its catalog is open (operator, 2026-09-30:
     *  "stop hardcoding models"). */
    internal val clientPicksModels: Boolean
        get() = auth.kind == AuthKind.Client.wire

    /** [roster] with a row for [pinned] when no row serves it under its own spelling. A provider that
     *  lists no models keeps the pre-discovery rule: its declared rows are the catalog, and only an
     *  empty one gains the pinned row. */
    internal fun withPinned(roster: List<ModelEntry>, head: ServingSelection): List<ModelEntry> {
        val pinned = head.pinnedModel
        if (pinned.isBlank() || pinned == FIRST_PUBLISHED_MODEL) return roster
        val bare = ModelTierSuffix.strip(pinned)
        val served = roster.any { ModelTierSuffix.strip(it.id) == bare }
        val declaredOnly = roster.isNotEmpty() && !discovery.selectsModels(this, head)
        return if (served || declaredOnly) roster else roster + pinnedOnly(pinned)
    }

    /** A forwarded client login keeps each native row's declared window as its ceiling: a head-wide
     *  window may narrow it, never widen it. Translated providers still replace declared targets with
     *  the head's window. An undeclared model stays below its published backend ceiling; an unpublished
     *  window takes the head's. The client uses each resulting row window as its usage-scaling divisor. */
    private fun headWindow(entry: ModelEntry, window: Long, discovered: List<DiscoveredModel>): Long =
        ProviderWindowCaps(this).headWindow(entry, window, discovered)
}

private class ProviderWindowCaps(private val provider: ProviderConfig) {
    fun localListedWindow(entry: ModelEntry, model: DiscoveredModel?): Long {
        val declared = provider.declaredWindowFor(entry.id)
        val served = model?.contextWindow?.takeIf { it > 0 }
        return when {
            declared != null && served != null -> minOf(declared, served)
            else -> declared ?: served ?: entry.contextWindow
        }
    }

    fun headWindow(entry: ModelEntry, window: Long, discovered: List<DiscoveredModel>): Long {
        val ceiling = when {
            provider.clientPicksModels -> entry.contextWindow.takeIf { it > 0 }
            provider.isLocal -> localServedWindow(entry, discovered)
            provider.models.any { it.id == entry.id } -> null
            else -> publishedWindow(entry, discovered)
        }
        return if (ceiling != null) minOf(window, ceiling) else window
    }

    private fun localServedWindow(entry: ModelEntry, discovered: List<DiscoveredModel>): Long? {
        val bare = ModelTierSuffix.strip(entry.id)
        return discovered.firstOrNull { bare in it.spellings }?.contextWindow?.takeIf { it > 0 }
    }

    private fun publishedWindow(entry: ModelEntry, discovered: List<DiscoveredModel>): Long? {
        val model = discovered.firstOrNull { it.id == entry.id }
        return model?.maxContextWindow?.takeIf { it > 0 } ?: model?.contextWindow?.takeIf { it > 0 }
    }
}

// Dialect / AuthConfig / ClaudeWrapperConfig / ClaudeSharingDefaults live in
// TopologySchema.kt (concentration, 2026-08-19); HeadModel / HeadConfig in HeadConfig.kt
// (concentration, 2026-09-23). Same-package FQCNs are unchanged.

internal const val DEFAULT_WINDOW_FLOOR: Long = 200_000
internal val headModelSlots = setOf("opus", "sonnet", "haiku", "fable")

/** What a control-plane port collision names as its owner in [Topology.portCollisions] — the
 *  dotted form [DaemonConfig.controlPort]'s own TOML key, so the report points at where to look
 *  and cannot be confused with a head key. */
public const val CONTROL_PLANE_OWNER: String = "daemon.controlPort"

/** What a LAN share port collision names as its owner in [Topology.portCollisions]: its own key path. */
public const val SHARE_PORT_OWNER: String = "share.port"

/** The version the Codex model list is asked as. The version is a claim about the CLIENT; measured 2026-09-22 against
 *  chatgpt.com/backend-api/codex: no version is HTTP 400, `0.1.0` an empty list, `0.200.0` and above all nine models.
 *  Pinning a codex-rs release instead would hide each new model until someone bumped it. */
internal const val CODEX_LIST_CLIENT_VERSION: String = "999.0.0"
