package splice.codemode.host

import splice.codemode.CodeModeHeap
import splice.codemode.DEFAULT_MAX_WORKERS
import splice.codemode.DEFAULT_POOL_MEMORY_MB

/** How the pool's hosts are admitted: how many may run, the memory the pool may reserve, and how long a session
 *  idles. */
public data class PoolLimits(
    public val maxWorkers: Int = DEFAULT_MAX_WORKERS,
    public val memoryBudgetMb: Long = DEFAULT_POOL_MEMORY_MB,
    public val idleTimeoutMs: Long = CodeModeHeap.idleTimeoutMs,
) {
    init {
        require(maxWorkers > 0) { "Code-mode host count must be positive" }
        require(memoryBudgetMb > 0) { "Code-mode pool memory budget must be positive" }
        require(idleTimeoutMs > 0) { "Code-mode session idle timeout must be positive" }
    }
}
