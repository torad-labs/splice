// NEW: session-owned native engines execute on a bounded, on-demand host process pool.
package splice.codemode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import splice.codemode.host.CodeModeCellStarts
import splice.codemode.host.CodeModeHostLauncher
import splice.codemode.host.CodeModeHostPool
import splice.codemode.host.CodeModeHostStart
import splice.codemode.host.CodeModePoolAdmission
import splice.codemode.host.CodeModePoolLease
import splice.codemode.host.CodeModePoolTimes
import splice.codemode.host.HostLaunch
import splice.codemode.host.PoolLimits
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.upstream.LifecycleScope
import splice.upstream.Ticker
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeSource
import splice.upstream.codemode.CodeModeSourcePart
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessElapsedNow
import splice.upstream.codemode.ProcessTicker
import splice.upstream.failure.CodeModeCapacityException
import splice.upstream.failure.CodeModeStartException
import splice.upstream.failure.CodeModeTimeoutException
import splice.upstream.failure.CodeModeWorkerLostException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

// why: retained compatibility hint; startup has its own deadline and parked source waits remain caller-owned.
internal const val DEFAULT_ADVANCE_TIMEOUT_MS: Long = 5_000

// why: JVM and native-isolate warm-up get a separate boot budget, never a script execution deadline.
internal const val DEFAULT_WORKER_START_TIMEOUT_MS: Long = 30_000

private const val LEGACY_SESSION: String = "unaddressed-runtime"

/** Sessions own engines and remain pinned to the host selected at their first cell: the fullest with a free slot. */
internal class JvmCodeModeRuntime(
    limits: PoolLimits = PoolLimits(),
    advanceTimeoutMs: Long = DEFAULT_ADVANCE_TIMEOUT_MS,
    private val launch: HostLaunch = HostLaunch(),
    private val ioDispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
    now: ElapsedClock = ProcessElapsedNow(),
    ticker: Ticker = ProcessTicker(),
) : CodeModeRuntime {
    @Volatile private var hostLifecycleLog = LogSink {}

    private val closed = AtomicBoolean()
    private val scope = LifecycleScope(ioDispatcher)

    init {
        require(advanceTimeoutMs > 0) { "Code-mode advance hint must be positive" }
    }

    private val launcher = CodeModeHostLauncher(launch, scope, ioDispatcher)
    private val pool = CodeModeHostPool(
        CodeModePoolAdmission(limits.maxWorkers, launch.heapMb, limits.memoryBudgetMb),
        scope,
        CodeModeHostStart(launcher::open),
        now,
        ticker,
        CodeModePoolTimes(CodeModeHeap.idleTimeoutMs, launch.startTimeoutMs),
        LogSink { hostLifecycleLog(it) },
    )
    private val cells = CodeModeCellStarts(pool, closed)

    /** Observes bounded host quarantine/replacement events; guest source and results are never included. */
    public fun observeHostLifecycle(log: LogSink) {
        hostLifecycleLog = log
    }

    override suspend fun start(source: String, tools: Set<String>, descriptions: Map<String, String>): CodeModeCell =
        startSession(LEGACY_SESSION, source, tools, descriptions)

    override suspend fun startSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
    ): CodeModeCell {
        // A refused source or tool name must not take an engine that nothing would give back.
        val frame = CodeModeWire.startFrame(source, tools, descriptions)
        return cells.start(openCell(sessionKey), frame, tools)
    }

    override suspend fun startStreaming(
        source: CodeModeSource,
        tools: Set<String>,
        descriptions: Map<String, String>,
    ): CodeModeCell = startStreamingSession(LEGACY_SESSION, source, tools, descriptions)

    override suspend fun startStreamingSession(
        sessionKey: String,
        source: CodeModeSource,
        tools: Set<String>,
        descriptions: Map<String, String>,
    ): CodeModeCell = when (val whole = source.read()) {
        is CodeModeSourcePart.Complete -> startSession(sessionKey, whole.text, tools, descriptions)
        is CodeModeSourcePart.Failed -> throw IOException(whole.error)
    }

    // This boundary ends before source exchange: only these failures prove source was never dispatched.
    private suspend fun openCell(sessionKey: String): CodeModePoolLease = Cancellables.runCatchingBestEffort {
        require(sessionKey.isNotBlank()) { "Code-mode session key is required" }
        check(!closed.get()) { "Code-mode runtime is closed" }
        withTimeoutOrNull(launch.startTimeoutMs) { openFromPool(sessionKey) }
            ?: throw CodeModeTimeoutException(launch.startTimeoutMs)
    }.getOrElse { error ->
        when (error) {
            is IllegalArgumentException -> throw error
            is CodeModeCapacityException -> throw error
            is IOException -> throw CodeModeStartException(error)
            is RuntimeException -> throw CodeModeStartException(error)
            else -> throw error
        }
    }

    private suspend fun openFromPool(sessionKey: String): CodeModePoolLease = try {
        pool.open(sessionKey)
    } catch (error: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (closed.get()) throw CodeModeWorkerLostException(error)
        throw error
    }

    override fun closeSession(sessionKey: String) {
        pool.closeSession(sessionKey)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                pool.close()
                cells.closeAll()
                launcher.close()
            } finally {
                scope.cancel()
            }
        }
    }
}
