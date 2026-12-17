package splice.provider.antigravity

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** ProcessBuilder wraps a native IOException. Classify the errno, never log its argv, paths or message. */
internal object AgyStartFailure {
    private val errno = Regex("""^error=(\d+),""")

    fun reason(cwd: Path, failure: IOException): String {
        val code = (failure.cause as? IOException)?.message?.let { errno.find(it)?.groupValues?.get(1) }
        return when {
            !Files.isDirectory(cwd) -> "working directory unavailable"
            code == "2" -> "agy or its interpreter not found (ENOENT); check the service PATH"
            code == "13" -> "permission denied: agy is not executable (EACCES)"
            code == "11" -> "process resources temporarily unavailable (EAGAIN)"
            code != null -> "process launch failed (OS error $code)"
            else -> "process launch failed; check agy and the working directory"
        }
    }
}
