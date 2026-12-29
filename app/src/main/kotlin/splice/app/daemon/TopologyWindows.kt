// NEW: V4-162 — the context windows splice.toml declares, re-read while the daemon runs, and the file
// version the daemon therefore RUNS (what /health publishes as topologyDigest).
//
// WHY. A context_window edit used to need a daemon restart because the topology is parsed once at
// boot, yet every window the daemon serves is a number splice authors itself: on the wire through
// usage scaling, and at launch through CLAUDE_CODE_MAX_CONTEXT_TOKENS. The operator, 2026-09-19:
// "we're a proxy, we can change those configurations at proxy time". So the windows follow the file
// and only discovered models also refresh (V4-440); declared rows, ports, auth, quirks and knobs stay boot-time.
//
// THE IDIOM IS CompactionInstructions.currentText: a stat per read, the bytes re-read only when the
// (modification time, size) stamp moved, and parsed only when their sha-256 moved. Reading, hashing
// and parsing happen OUTSIDE the monitor (kt-no-blocking-io-under-monitor), which only publishes, and
// a reader that finds another thread mid-refresh answers from what is published instead of waiting.
//
// WHAT THE DAEMON RUNS: the booted bytes, or a later version whose windows are all in force and whose
// every other key equals boot's (Topology.withoutWindows). A window-only or comment-only edit leaves
// nothing stale; any other edit reads stale until a restart, as before.
//
// THE GATEWAY'S PROVIDERS FOLLOW TOO (Dec 15, 2026). Only heads were attached, so the door, Claude Desktop's model
// list and the published catalog (PublishedCatalog), which all read the providers the gateway serves, kept a provider's
// boot windows until a restart, though `PUT /api/topology` answered a window-only edit with `restart_required: false`.
// A served provider attaches under its config layer's key (`providers.<name>`). The published catalog follows through
// its drift check (DesktopProviders.check, LineupDrift), which reads every served provider's catalog, and so this file,
// on the credential beat and at each read, and publishes again when a window differs from the one it was built with.
//
// NEVER-BELOW-STATUS-QUO: a file that does not parse, a head whose new declaration fails catalogFor,
// a head or provider no longer declared, and a local runtime that refuses a window all keep the
// windows in force and say why in daemon.log, and that version does not become the running one. A
// local-runtime head (FEATURES.md §10) is asked about a new window the way boot asks it
// (LocalProbeInputs.check), on this class's own scope: the question is network, and a window read
// sits on the request path of a turn, a statusline post and /health.
package splice.app.daemon

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splice.app.provider.LiveRosterCatalog
import splice.app.provider.ProviderBuild
import splice.core.model.LiveWindows
import splice.core.model.ModelCatalog
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.diagnostics.probe.LocalProbeInputs
import splice.diagnostics.probe.LocalRowsCheck
import splice.storage.compaction.CompactionInstructions
import splice.topology.HeldBack
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The catalog a head boots with from a declared topology — HeadBuildInputs.catalogFor in production,
 *  so a re-read resolves through exactly the knob remap and override boot applied. */
internal fun interface HeadCatalogs {
    fun catalogFor(key: String, head: HeadConfig, provider: ProviderConfig, legacyKnobsGovern: Boolean): ModelCatalog

    /** The catalog [build], the gateway's build of a provider, takes from [declared] (HeadBuildInputs.servedCatalog in
     *  production); null once the file no longer declares the provider, and in a rig that serves none. */
    fun servedCatalogFor(build: ProviderBuild, declared: Topology): ModelCatalog? = null
}

/** What a local runtime refuses in a head's new windows, one line per row; empty when it accepts them
 *  or cannot be asked (a runtime that is down, or lists no models, boots unchecked too). */
internal fun interface LocalWindowCheck {
    fun refusals(key: String, provider: ProviderConfig, catalog: ModelCatalog): List<String>
}

/** The production [LocalWindowCheck]: [LocalProbeInputs.check], with the key the head itself reads. */
internal class RuntimeWindowCheck(private val env: EnvReader = EnvReader(System::getenv)) : LocalWindowCheck {
    private val inputs = LocalProbeInputs()

    override fun refusals(key: String, provider: ProviderConfig, catalog: ModelCatalog): List<String> =
        when (val found = inputs.check(provider, inputs.bearer(key, provider, env), catalog)) {
            is LocalRowsCheck.Checked -> found.refused.map { "'${it.id}': ${it.reason}" }
            LocalRowsCheck.Down, is LocalRowsCheck.Unlisted -> emptyList()
        }
}

internal class TopologyWindows(
    private val path: Path?,
    private val boot: Topology,
    bootDigest: String,
    private val catalogs: HeadCatalogs,
    private val log: LogSink,
    private val local: LocalWindowCheck = RuntimeWindowCheck(),
    /** Owned here, like AuthProbeLoop's: the local-runtime questions end with Daemon.stop ([close]). */
    private val scope: CoroutineScope = LifecycleScope(ProcessDispatchers().background()),
    private val snapshot: TopologySnapshot? = path?.let { TopologySnapshot(it) },
    private val compaction: CompactionInstructions? = null,
    private val bootOff: List<SwitchedOff> = boot.off,
) : RunningTopology {

    /** What one head booted with, or with [served] set, the gateway's build of a provider. */
    private data class Head(
        val boot: ModelCatalog,
        val legacyKnobsGovern: Boolean,
        val local: Boolean,
        val served: ProviderBuild? = null,
    ) {
        /** Its catalog as [declared] declares it, attached under [key]; null once the file no longer declares it. */
        fun declaredIn(key: String, declared: Topology, catalogs: HeadCatalogs): ModelCatalog? {
            if (served != null) return catalogs.servedCatalogFor(served, declared)
            val headCfg = declared.heads[key] ?: return null
            val provider = declared.providers[headCfg.provider]
            return provider?.let { catalogs.catalogFor(key, headCfg, it, legacyKnobsGovern) }
        }

        /** The key a local runtime's key is read by and the provider it is asked on: a served provider's own, as its
         *  build asked at boot, else the provider [declared] names for [key]'s head. */
        fun runtimeIn(key: String, declared: Topology): Pair<String, ProviderConfig> =
            served?.let { it.key to it.providerCfg }
                ?: (key to declared.providers.getValue(declared.heads.getValue(key).provider))
    }

    /** The file as last stat'ed; only a moved stamp re-reads the bytes. */
    private data class Stamp(val modified: FileTime, val size: Long)

    /** Everything a read answers from, replaced whole under [lock]. */
    private data class Published(
        val stamp: Stamp?,
        /** sha-256 of the bytes last read. */
        val seen: String,
        /** The version the daemon runs. */
        val running: String,
        /** Heads whose windows moved since boot; a head absent here answers its boot windows. */
        val live: Map<String, ModelCatalog> = emptyMap(),
        /** Local-runtime heads whose new windows wait for their runtime's answer. */
        val pending: Map<String, ModelCatalog> = emptyMap(),
        /** [seen] becomes [running] once nothing is pending: it differs from boot only in windows, and
         *  every head took its new declaration. */
        val candidate: Boolean = false,
    )

    /** `[daemon] mcp_share` as the file says it now (MCP hub step 3); null while the file never said it. */
    @Volatile
    private var share: Boolean? = HeldBack(boot).daemon().mcpShare

    /** #525 (Nov 13, 2026): heads attach one by one, and the first serves while the last is still assembled.
     *  A re-read in between would publish to the heads attached so far and never reach the rest, so the daemon
     *  holds re-reads until every head has attached. A read meanwhile answers what the daemon booted with. */
    @Volatile
    var assembling: Boolean = false

    /** The version last said to be unreadable, so each read that tries it again does not say so again. */
    @Volatile
    private var saidUnreadable: Stamp? = null

    private val heads = ConcurrentHashMap<String, Head>()
    private val lock = Any()

    // A null stamp: the first read re-reads the bytes once, which also covers an edit that landed
    // between Main's boot read and this constructor.
    private val published = AtomicReference(Published(stamp = null, seen = bootDigest, running = bootDigest))
    private val refreshing = AtomicBoolean(false)

    /** [ctx] with its catalog's windows following splice.toml from now on: its head's block, or for the gateway's build
     *  of a provider, attached under [servedAs] (its config layer's key), that provider's table. */
    fun attach(ctx: ProviderBuild, legacyKnobsGovern: Boolean, servedAs: String? = null): ProviderBuild {
        val key = servedAs ?: ctx.key
        heads[key] = Head(ctx.catalog, legacyKnobsGovern, ctx.providerCfg.isLocal, ctx.takeIf { servedAs != null })
        return LiveRosterCatalog(ctx, LiveWindows { current(key) }).attached()
    }

    @Volatile
    private var currentOff = bootOff

    override fun off(): List<SwitchedOff> {
        refresh()
        return currentOff
    }

    override fun digest(): String {
        refresh()
        return published.get().running
    }

    override fun stale(): Boolean {
        refresh()
        return published.get().let { it.seen != it.running }
    }

    /** Whether MCP servers are shared between sessions, as splice.toml says it now: absent reads as shared. */
    val mcpShare: Boolean
        get() {
            refresh()
            return share ?: true
        }

    fun close() {
        scope.cancel()
    }

    private fun current(key: String): ModelCatalog? {
        refresh()
        return published.get().live[key]
    }

    private fun refresh() {
        val file = path?.takeUnless { assembling } ?: return
        val stamp = stampOf(file) ?: return
        if (stamp == published.get().stamp || !refreshing.compareAndSet(false, true)) return
        try {
            reread(file, stamp)
        } finally {
            refreshing.set(false)
        }
    }

    private fun stampOf(file: Path): Stamp? =
        // Fail-open by design, as TopologyLoader.currentDigest: a splice.toml that cannot be stat'ed right now (an
        // editor's rename-save in flight) keeps the windows in force, so null IS the whole reading.
        try {
            Stamp(Files.getLastModifiedTime(file), Files.size(file))
        } catch (failure: java.io.IOException) {
            HandledFailures.record("topology_windows.stat", failure, log)
            null
        }

    private fun reread(file: Path, stamp: Stamp) {
        val bytes = Cancellables.runCatchingCancellable { Files.readAllBytes(file) }
            .getOrElse { failure ->
                // The stamp stays the old one, so the next read tries again: reading allowed again moves neither the
                // file's time nor its size.
                if (saidUnreadable != stamp) {
                    log("[topology] $file unreadable (${SafeFailureText.render(failure)}); context windows unchanged\n")
                }
                saidUnreadable = stamp
                return
            }
        saidUnreadable = null
        val digest = TopologyLoader.sha256Hex(bytes)
        if (digest == published.get().seen) return remember(stamp)
        val declared = Cancellables.runCatchingCancellable { checkNotNull(snapshot)(bytes.toString(Charsets.UTF_8)) }
            .onFailure {
                log(
                    "[topology] splice.toml does not parse (${SafeFailureText.render(it)}); context windows " +
                        "unchanged until it does, and `splice doctor` names the line\n",
                )
            }
            .getOrNull()
        if (declared == null) {
            synchronized(lock) {
                val now = published.get()
                published.set(now.copy(stamp = stamp, seen = digest, pending = emptyMap(), candidate = false))
            }
            return
        }
        currentOff = bootOff.filterNot { it.inert } + declared.off.filter { it.inert }
        share = HeldBack(declared).daemon().mcpShare
        val broken = declared.switchedOff("compaction")
        broken?.let { log("[topology] [compaction] unchanged: ${it.reason}\n") }
        // A table that breaks a rule leaves the rules in force and says why.
        apply(stamp, digest, declared, rulesInForce = broken == null && reloaded(declared))
    }

    /** Whether the compaction rules [declared] states are the ones in force now. */
    private fun reloaded(declared: Topology): Boolean {
        val rules = compaction ?: return true
        val failure = Cancellables.runCatchingBestEffort { rules.reload(declared.compaction) }.exceptionOrNull()
            ?: return true
        HandledFailures.record("topology_windows.compaction_reload", failure, log)
        log("[topology] [compaction] unchanged: ${SafeFailureText.render(failure)}\n")
        return false
    }

    /** The same bytes: only the stamp moves, so the next read does not read them again. */
    private fun remember(stamp: Stamp) {
        synchronized(lock) { published.set(published.get().copy(stamp = stamp)) }
    }

    /** Publish [declared]'s windows: at once for a head whose windows moved, after its runtime's
     *  answer for a local-runtime head. Without its compaction rules in force the daemon does not run this version. */
    private fun apply(stamp: Stamp, digest: String, declared: Topology, rulesInForce: Boolean) {
        val fresh = heads.mapValues { (key, head) ->
            declaredCatalog(key, head, declared)?.let(head.boot::withWindowsOf)
        }
        val sameBoot = rulesInForce && declared.withoutLiveKeys() == boot.withoutLiveKeys()
        val candidate = sameBoot && fresh.values.none { it == null }
        val moved = mutableListOf<String>()
        val asks = synchronized(lock) {
            val now = published.get()
            val live = now.live.toMutableMap()
            val pending = mutableMapOf<String, ModelCatalog>()
            fresh.forEach { (key, merged) -> merged?.let { place(key, it, live, pending)?.let(moved::add) } }
            val running = if (candidate && pending.isEmpty()) digest else now.running
            published.set(Published(stamp, digest, running, live, pending, candidate))
            pending.toMap()
        }
        moved.forEach(log::invoke)
        asks.forEach { (key, merged) -> ask(key, merged, digest, declared) }
    }

    /** Where [key]'s re-read [merged] catalog goes, under [lock]: nowhere when its windows did not
     *  move, to [pending] for a local-runtime head, else straight into [live] — the log line then. */
    private fun place(
        key: String,
        merged: ModelCatalog,
        live: MutableMap<String, ModelCatalog>,
        pending: MutableMap<String, ModelCatalog>,
    ): String? {
        val head = heads.getValue(key)
        val inForce = live[key] ?: head.boot
        return when {
            merged == inForce -> null
            head.local -> {
                pending[key] = merged
                null
            }
            else -> {
                live[key] = merged
                "[$key] context windows re-read from splice.toml: ${changes(inForce, merged)}\n"
            }
        }
    }

    private fun declaredCatalog(key: String, head: Head, declared: Topology): ModelCatalog? =
        Cancellables.runCatchingCancellable { head.declaredIn(key, declared, catalogs) }
            .onSuccess { if (it == null) log("[$key] splice.toml no longer declares it; context windows unchanged\n") }
            .onFailure { log("[$key] context windows unchanged: ${SafeFailureText.render(it)}\n") }
            .getOrNull()

    /** Ask [key]'s local runtime about [merged] off the request path, then publish or refuse it —
     *  unless a newer read of the file superseded the question meanwhile. */
    private fun ask(key: String, merged: ModelCatalog, digest: String, declared: Topology) {
        val (asks, provider) = heads.getValue(key).runtimeIn(key, declared)
        scope.launch {
            val refused = withContext(ProcessDispatchers().io()) { local.refusals(asks, provider, merged) }
            val said = synchronized(lock) {
                val now = published.get()
                if (now.seen != digest || now.pending[key] != merged) return@launch
                val pending = now.pending - key
                if (refused.isNotEmpty()) {
                    published.set(now.copy(pending = pending, candidate = false))
                    "[$key] local runtime refuses the edited context window (${refused.joinToString("; ")}); " +
                        "the windows in force stay\n"
                } else {
                    val running = if (now.candidate && pending.isEmpty()) digest else now.running
                    val inForce = now.live[key] ?: heads.getValue(key).boot
                    published.set(now.copy(live = now.live + (key to merged), pending = pending, running = running))
                    "[$key] context windows re-read from splice.toml: ${changes(inForce, merged)}\n"
                }
            }
            log(said)
        }
    }

    /** "local-27b 131072 -> 245760, default 131072 -> 245760": what an edit moved, for the log. */
    private fun changes(before: ModelCatalog, after: ModelCatalog): String {
        val rows = before.models.zip(after.models)
            .filter { (was, now) -> was.contextWindow != now.contextWindow }
            .map { (was, now) -> "${now.id} ${was.contextWindow} -> ${now.contextWindow}" }
        val rest = listOfNotNull(
            "extra_windows".takeIf { before.windows.extraWindows != after.windows.extraWindows },
            "window_rules".takeIf { before.windows.windowRules != after.windows.windowRules },
            "default ${before.defaultContextWindow} -> ${after.defaultContextWindow}"
                .takeIf { before.defaultContextWindow != after.defaultContextWindow },
        )
        return (rows + rest).joinToString(", ")
    }
}
