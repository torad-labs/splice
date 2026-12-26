package splice.codemode.host

import splice.codemode.DEFAULT_MAX_WORKERS
import splice.codemode.DEFAULT_POOL_MEMORY_MB

/** How the pool's hosts are admitted: how many may run, and the memory the pool may reserve. */
public data class PoolLimits(
    public val maxWorkers: Int = DEFAULT_MAX_WORKERS,
    public val memoryBudgetMb: Long = DEFAULT_POOL_MEMORY_MB,
) {
    init {
        require(maxWorkers > 0) { "Code-mode host count must be positive" }
        require(memoryBudgetMb > 0) { "Code-mode pool memory budget must be positive" }
    }
}
