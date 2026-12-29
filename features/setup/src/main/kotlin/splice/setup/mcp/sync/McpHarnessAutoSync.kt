// Automatic MCP harness synchronization in the daemon lifecycle: runs once at daemon startup and
// watches `~/.claude.json` (plus Splice's registry and registered services) for changes with a
// debounced stat/mtime loop. It syncs the harnesses recorded in `McpUserRegistry`, and an installed `agy` that is not
// recorded where Claude Desktop runs on splice or agy's file already has an entry of splice's (AgyAutoSyncEligibility).
// Shares the control plane's harness sync mutex so in-daemon manual syncs and auto-syncs serialize.
package splice.setup.mcp.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splice.client.mcp.McpServiceRegistry
import splice.core.mcp.McpHarness
import splice.core.mcp.McpServerInput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.desktop.mcp.AgyAutoSyncEligibility
import splice.mcp.harness.McpHarnessDiscovery
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.McpStrictSyncSnapshot
import splice.mcp.harness.McpSyncReport
import splice.mcp.harness.McpSyncSnapshot
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import splice.upstream.Ticker
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.codemode.ProcessWaiter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

// why: 2 seconds keeps `~/.claude.json` edits responsive across harnesses without re-parsing unchanged registrations.
private const val MCP_WATCH_POLL_MS = 2_000L

// why: 500ms coalesces rapid atomic write-temp-and-rename bursts from Claude Code before re-reading and syncing.
private const val MCP_WATCH_DEBOUNCE_MS = 500L

// why: exponential retry backoff caps at 2^4 = 16 poll ticks (~32s) so persistent failures do not busy-loop.
private const val MCP_RETRY_MAX_SHIFT = 4

/** Timing seams for [McpHarnessAutoSync], keeping constructor arity compact and tests wall-clock-free. */
public data class McpAutoSyncTiming(
    public val ticker: Ticker = ProcessTicker(),
    public val waiter: Waiter = ProcessWaiter(),
)

/** Keeps connected harnesses synchronized with `~/.claude.json`, the Splice registry, and services at boot and on edits. */
public class McpHarnessAutoSync(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader = paths.envReader,
    private val log: LogSink = LogSink {},
    private val seams: McpHarnessSyncSeams = McpHarnessSyncSeams(),
    private val syncLock: Mutex = Mutex(),
    private val timing: McpAutoSyncTiming = McpAutoSyncTiming(),
) {
    private val io = ProcessDispatchers().io()
    private val registry = McpUserRegistry(paths)
    private val discovery = McpHarnessDiscovery(home, env, seams.osName)
    private val agyEligibility = AgyAutoSyncEligibility(home, paths, env, seams.osName)
    private val snapshotReader = McpStrictSyncSnapshot(home, paths, env, registry)
    private val services = McpServiceRegistry(home, env, paths)
    private var lastStamps: List<FileStamp?> = emptyList()
    private var lastFingerprint: SyncFingerprint? = null
    private var pendingRetry: Boolean = false
    private var consecutiveFailures: Int = 0
    private var retryTicksRemaining: Int = 0

    /** Runs one startup sync and then watches source files in [scope] until the daemon cancels the scope. */
    public fun watch(scope: CoroutineScope) {
        scope.launch {
            runSafe("startup") { syncOnStartup() }
            while (timing.ticker.awaitTick(MCP_WATCH_POLL_MS)) {
                Cancellables.runCatchingBestEffort { runSafe("watch") { checkForChanges() } }.onFailure { failure ->
                    log("[mcp-sync] watch error (${SafeFailureText.render(failure)})\n")
                    HandledFailures.record("mcp_harness_auto_sync.watch_loop", failure)
                }
            }
        }
    }

    /** Performs one startup synchronization pass for harnesses already recorded as connected. */
    public suspend fun syncOnStartup(): Boolean = syncLock.withLock {
        withContext(io) {
            val stamps = readStamps()
            if (agyEligibility.effectiveHarnesses(registry.read().harnesses).isEmpty()) {
                resetSettled(stamps, fingerprint = null)
                false
            } else {
                attemptSync(stamps, reason = "startup", force = true)
            }
        }
    }

    /** Checks watched file stamps and triggers a debounced sync on edits or bounded retry after a failed sync. */
    public suspend fun checkForChanges(): Boolean = syncLock.withLock {
        val current = withContext(io) { readStamps() }
        val stampsMoved = current != lastStamps
        val retryDue = !stampsMoved && pendingRetry && --retryTicksRemaining <= 0
        if (!stampsMoved && !retryDue) return@withLock false
        if (stampsMoved) timing.waiter.wait(MCP_WATCH_DEBOUNCE_MS)
        withContext(io) {
            val settled = if (stampsMoved) readStamps() else current
            if (agyEligibility.effectiveHarnesses(registry.read().harnesses).isEmpty()) {
                resetSettled(settled, fingerprint = null)
                false
            } else {
                attemptSync(settled, reason = if (stampsMoved) "change" else "retry", force = pendingRetry)
            }
        }
    }

    private suspend fun attemptSync(stamps: List<FileStamp?>, reason: String, force: Boolean): Boolean {
        val snapshot = readSnapshotOrRecordFailure(stamps, reason) ?: return false
        val effective = agyEligibility.effectiveHarnesses(snapshot.harnesses)
        val fingerprint = SyncFingerprint(
            effective,
            snapshot.inputs.sortedBy(McpServerInput::name),
        )
        return when {
            effective.isEmpty() -> {
                resetSettled(stamps, fingerprint = null)
                false
            }
            !force && fingerprint == lastFingerprint -> {
                lastStamps = stamps
                false
            }
            else -> runSync(snapshot.copy(harnesses = effective), fingerprint, stamps, reason)
        }
    }

    private fun readSnapshotOrRecordFailure(stamps: List<FileStamp?>, reason: String): McpSyncSnapshot? = try {
        snapshotReader.read()
    } catch (failure: IOException) {
        recordFailure(stamps)
        log("[mcp-sync] $reason skipped: ${SafeFailureText.render(failure)}\n")
        null
    }

    private suspend fun runSync(
        snapshot: McpSyncSnapshot,
        fingerprint: SyncFingerprint,
        stamps: List<FileStamp?>,
        reason: String,
    ): Boolean = try {
        val report = McpHarnessSync(home, paths, env, log, seams).syncInputs(snapshot.harnesses, snapshot.inputs)
        if (report.allOk) resetSettled(stamps, fingerprint) else recordFailure(stamps)
        logReport(reason, report)
        report.outcomes.any { it.changed }
    } catch (failure: IOException) {
        recordFailure(stamps)
        log("[mcp-sync] $reason failed (${SafeFailureText.render(failure)})\n")
        false
    }

    private fun resetSettled(stamps: List<FileStamp?>, fingerprint: SyncFingerprint?) {
        lastStamps = stamps
        lastFingerprint = fingerprint
        pendingRetry = false
        consecutiveFailures = 0
        retryTicksRemaining = 0
    }

    private fun recordFailure(stamps: List<FileStamp?>) {
        lastStamps = stamps
        val shift = minOf(consecutiveFailures, MCP_RETRY_MAX_SHIFT)
        consecutiveFailures += 1
        retryTicksRemaining = 1 shl shift
        pendingRetry = true
    }

    private fun logReport(reason: String, report: McpSyncReport) {
        val updated = report.outcomes.filter { it.ok && it.changed }.map { it.harness.wire }
        if (updated.isNotEmpty()) {
            log("[mcp-sync] $reason: synced ${updated.joinToString(", ")} (${report.serverCount} server(s))\n")
        }
        val failed = report.outcomes.filter { !it.ok }.map { "${it.harness.wire} (${it.detail})" }
        if (failed.isNotEmpty()) {
            log("[mcp-sync] $reason: failed for ${failed.joinToString("; ")}\n")
        }
        report.registrySaveError?.let { why ->
            log("[mcp-sync] $reason: failed to save connected harnesses ($why)\n")
        }
    }

    private fun readStamps(): List<FileStamp?> =
        (listOf(discovery.claudeCodeFile(), registry.file, paths.desktopFile) + services.files()).map(::stampOf)

    private fun stampOf(path: Path): FileStamp? = try {
        if (!Files.isRegularFile(path)) {
            null
        } else {
            FileStamp(path, Files.getLastModifiedTime(path), Files.size(path))
        }
    } catch (failure: IOException) {
        HandledFailures.record("mcp_harness_auto_sync.stat", failure)
        null
    }

    private suspend inline fun runSafe(phase: String, block: () -> Unit) {
        val result = Cancellables.runCatchingBestEffort { block() }.onFailure { failure ->
            log("[mcp-sync] $phase error (${SafeFailureText.render(failure)})\n")
        }
        HandledFailures.recordResult(result, "mcp_harness_auto_sync.$phase")
    }

    private data class FileStamp(val path: Path, val modified: FileTime, val size: Long)

    private data class SyncFingerprint(
        val harnesses: Set<McpHarness>,
        val entries: List<McpServerInput>,
    )
}
