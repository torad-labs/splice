package splice.mods

/** Runner-owned status. Reads take no file or process I/O; a change asks the runner to reconcile the roster. */
public interface ModRuntimeStatus {
    public val handoverDropped: Long get() = 0
    public fun of(name: String): ModRuntime?
    public fun changed(name: String)

    /** The mod called [name] was granted a capability: it has what that opens without a restart. */
    public fun granted(name: String) {}
    public suspend fun settled(name: String) {}
}

public enum class ModRuntimeState(public val wire: String) {
    STARTING("starting"),
    RUNNING("running"),
    RESTARTING("restarting"),
    STUCK("stuck"),
    FAILED("failed"),
    DISABLED("disabled"),
}

public data class ModRuntime(
    public val state: ModRuntimeState,
    public val why: String? = null,
    public val dropped: Long = 0,
    public val pid: Long? = null,
    public val loaded: ModLoadFacts? = null,
    public val diagnostics: ModDiagnostics = ModDiagnostics(),
)

public data class ModLoadFacts(
    public val notice: String,
    public val served: Set<String>,
    public val refused: List<String>,
    public val declaredNotServed: List<String>,
    public val bunVersion: String?,
    /** What the mod uses, by the capability it needs. */
    public val uses: Map<String, List<String>> = emptyMap(),
)

public data class ModDiagnostics(
    public val droppedByEvent: Map<String, Long> = emptyMap(),
    public val droppedTransport: Long = 0,
    public val droppedLogLines: Long = 0,
    public val restartsInWindow: Int = 0,
    public val lastError: String? = null,
    public val bunPath: String? = null,
)

internal object PendingMods : ModRuntimeStatus {
    override fun of(name: String): ModRuntime? = null
    override fun changed(name: String) = Unit
}
