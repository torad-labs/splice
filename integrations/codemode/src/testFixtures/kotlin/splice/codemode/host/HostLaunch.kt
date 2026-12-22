package splice.codemode.host

import splice.codemode.DEFAULT_HEAP_MB
import splice.codemode.DEFAULT_WORKER_START_TIMEOUT_MS
import splice.codemode.WorkerSpawn
import splice.codemode.referenceWorker
import java.nio.file.Path

/** How one host process is started: its heap, the JVM and classpath it runs, the OS boundary that spawns it, and how
 *  long it has to come up. */
internal data class HostLaunch(
    public val heapMb: Int = DEFAULT_HEAP_MB,
    public val classpath: String = referenceWorker.runningClasspath(),
    public val javaExecutable: String = Path.of(System.getProperty("java.home"), "bin", "java").toString(),
    public val spawn: WorkerSpawn = WorkerSpawn(ProcessBuilder::start),
    public val startTimeoutMs: Long = DEFAULT_WORKER_START_TIMEOUT_MS,
) {
    init {
        require(startTimeoutMs > 0) { "Code-mode worker start timeout must be positive" }
        require(heapMb > 0) { "Code-mode host heap must be positive" }
        require(classpath.isNotBlank()) { "Code-mode worker classpath is required" }
    }
}
