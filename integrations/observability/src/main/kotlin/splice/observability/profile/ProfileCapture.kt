package splice.observability.profile

import splice.observability.runtime.PerfProfileRequest
import java.nio.file.Path
import java.util.concurrent.ScheduledExecutorService

/** A single owned capture. close stops it on success, cancellation and setup/copy failures. */
public interface ProfileCapture : AutoCloseable {
    public val fromMs: Long? get() = null
    public val untilMs: Long? get() = null
    public fun start()
    public fun finish(destination: Path)
}

internal class ProfileUnavailable : java.io.IOException("Profiler mode unavailable")
internal class ProfileOversized : java.io.IOException("Profile exceeds the artifact byte limit")
internal class ProfileTimedOut : java.io.IOException("Profile control deadline expired")

public fun interface ProfileCaptureFactory {
    public fun create(
        request: PerfProfileRequest,
        nativeExecutable: Path?,
        supervisor: ScheduledExecutorService,
    ): ProfileCapture
}

internal object DefaultProfileCaptures : ProfileCaptureFactory {
    override fun create(
        request: PerfProfileRequest,
        nativeExecutable: Path?,
        supervisor: ScheduledExecutorService,
    ): ProfileCapture =
        if (request.profiler == "jfr") {
            JfrCapture(
                request,
            )
        } else {
            NativeCapture(request, checkNotNull(nativeExecutable), supervisor)
        }
}
