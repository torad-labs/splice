package splice.observability.runtime

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

public data class PerfProfileRequest(
    public val profiler: String = "jfr",
    public val mode: String = "cpu",
    public val durationSeconds: Int = 60,
)

public data class PerfProfileArtifact(
    public val id: String,
    public val path: Path,
    public val sizeBytes: Long,
    public val mediaType: String,
)

/** Bounded, explicit local captures; returned artifacts are validated managed files. */
public interface PerfProfiles {
    public fun capabilities(): JsonObject

    public fun start(request: PerfProfileRequest): JsonObject

    public fun stop(id: String): JsonObject

    public fun status(id: String? = null): JsonObject

    public fun artifact(id: String): PerfProfileArtifact?

    /** Opens a bounded reader that keeps its artifact retained until the caller closes it. */
    public fun openArtifact(id: String): PerfProfileRead? = null
}

/** A single admitted download. Close after delivery, including failed or cancelled delivery. */
public interface PerfProfileRead : AutoCloseable {
    public val artifact: PerfProfileArtifact

    /** Reads at most [PERF_PROFILE_READ_BUFFER_BYTES] into the caller's reusable buffer. */
    public fun read(buffer: ByteArray): Int
}

// why: Stream profile downloads in bounded reusable chunks instead of allocating the complete artifact.
public const val PERF_PROFILE_READ_BUFFER_BYTES: Int = 64 * 1_024
