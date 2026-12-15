package splice.lifecycle.gym

import java.nio.file.Path

public sealed class GymPosixLoadResult {
    public data class Available(public val bridge: GymPosixBridge) : GymPosixLoadResult()
    public data class Unavailable(public val reason: String) : GymPosixLoadResult()
}

/** Linux Gym operations. All Failed results carry positive Linux errno values, never input text. */
public interface GymPosixBridge {
    public fun spawnWithFd5(spec: GymChildSpawnSpec): GymSpawnResult

    /** Creates only the immediate parent if missing. Existing parents must be owned by us and 0700.
     * Neither a file nor a symlink is replaced. */
    public fun openPrivateEvidenceFile(path: Path): GymEvidenceFileResult

    /** Returns the original bytes (including any newline) of a private, owned, regular 1..4096 byte file. */
    public fun readPrivateKeyFile(path: Path): GymKeyFileResult
}

/** Literal execve arguments: [argv] includes argv[0], [envp] is the complete environment, not additions. */
public data class GymChildSpawnSpec(
    public val executablePath: String,
    public val argv: List<String>,
    public val envp: List<String>,
    public val workDir: String? = null,
) {
    override fun toString(): String = "GymChildSpawnSpec(redacted)"
}

public sealed class GymSpawnResult {
    public class Started(public val child: GymNativeChild) : GymSpawnResult() {
        public inline fun <T> use(block: (GymNativeChild) -> T): T = child.use(block)
    }

    public data class Failed(public val errno: Int) : GymSpawnResult()
}

public sealed class GymEvidenceFileResult {
    public class Opened(public val file: GymEvidenceFile) : GymEvidenceFileResult() {
        public inline fun <T> use(block: (GymEvidenceFile) -> T): T = file.use(block)
    }

    public data class Failed(public val errno: Int) : GymEvidenceFileResult()
}

public sealed class GymKeyFileResult {
    public class Read(public val bytes: ByteArray) : GymKeyFileResult() {
        override fun toString(): String = "GymKeyFileResult.Read(redacted)"
    }

    public data class Failed(public val errno: Int) : GymKeyFileResult()
}

internal object LinuxGymBridge : GymPosixBridge {
    override fun spawnWithFd5(spec: GymChildSpawnSpec): GymSpawnResult {
        val result = GymPosixNative.spawnWithFd5(
            spec.executablePath,
            spec.argv.toTypedArray(),
            spec.envp.toTypedArray(),
            spec.workDir,
        )
        // JNI returns [negative errno or zero, pid, parent socket, eventfd].
        val (error, pid, socket) = result
        if (error != 0L) return GymSpawnResult.Failed(-error.toInt())
        return GymSpawnResult.Started(LinuxGymChild(pid, socket.toInt(), result.last().toInt()))
    }

    override fun openPrivateEvidenceFile(path: Path): GymEvidenceFileResult {
        val target = path.toAbsolutePath()
        val name = target.fileName ?: return GymEvidenceFileResult.Failed(EINVAL)
        val fd = GymPosixNative.openPrivateEvidenceFile(target.parent.toString(), name.toString())
        return if (fd < 0) GymEvidenceFileResult.Failed(-fd) else GymEvidenceFileResult.Opened(LinuxGymEvidenceFile(fd))
    }

    override fun readPrivateKeyFile(path: Path): GymKeyFileResult = try {
        GymKeyFileResult.Read(GymPosixNative.readPrivateKeyFile(path.toAbsolutePath().toString()))
    } catch (failure: GymKeyReadFailure) {
        GymKeyFileResult.Failed(failure.errno)
    }
}

// why: Linux EINVAL, for inputs rejected before reaching the syscall.
internal const val EINVAL = 22
