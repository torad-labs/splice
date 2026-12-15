package splice.lifecycle.gym

import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import splice.lifecycle.seatd.SeatdPlatform
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Only an explicit load extracts the bundled library. Unsupported hosts do no filesystem work. */
public object GymPosixSupport {
    private val platform = SeatdPlatform()
    private var loaded = false

    public fun isSupportedHost(): Boolean = platform.linux && platform.key() != null

    @Synchronized
    public fun load(): GymPosixLoadResult {
        if (!isSupportedHost()) {
            return GymPosixLoadResult.Unavailable("Gym requires Linux on x86_64 or aarch64")
        }
        return try {
            if (!loaded) extractAndLoad()
            GymPosixLoadResult.Available(LinuxGymBridge)
        } catch (failure: IOException) {
            unavailable(failure)
        } catch (failure: LinkageError) {
            unavailable(failure)
        } catch (failure: IllegalCallerException) {
            unavailable(failure)
        } catch (failure: SecurityException) {
            unavailable(failure)
        }
    }

    private fun unavailable(failure: Throwable): GymPosixLoadResult.Unavailable =
        GymPosixLoadResult.Unavailable("Cannot load the Gym native library: ${SafeFailureText.render(failure)}")

    private fun extractAndLoad() {
        val name = System.mapLibraryName("gym_supervisor")
        val resource = "/native/gym-supervisor/${platform.key()}/$name"
        val bytes = javaClass.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw IOException("Missing Gym native resource")
        val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val dir = Files.createTempDirectory("splice-gym-", privateMode)
        val library = dir.resolve(name)
        try {
            SecureFile.createNew0600(library, bytes)
            System.load(library.toAbsolutePath().toString())
            loaded = true
        } finally {
            // Linux keeps the mapped image alive; neither the library nor its directory needs to persist.
            Files.deleteIfExists(library)
            Files.deleteIfExists(dir)
        }
    }
}

// Constructed by JNI. Never carry key material, filenames or a platform error message through the exception.
internal class GymKeyReadFailure(val errno: Int) : IOException("Gym key read refused (errno $errno)")

/** Raw descriptors and the negative errno convention stop at this package boundary. */
internal object GymPosixNative {
    external fun spawnWithFd5(path: String, argv: Array<String>, envp: Array<String>, dir: String?): LongArray
    external fun sendPacket(fd: Int, data: ByteArray, len: Int): Int
    external fun recvPacket(fd: Int, wakeFd: Int, buf: ByteArray, maxLen: Int): Int
    external fun wakeEventFd(wakeFd: Int): Int
    external fun shutdownSocket(fd: Int)
    external fun closeFd(fd: Int)
    external fun signalChild(pid: Long, sig: Int): Int
    external fun waitChild(pid: Long, timeoutMs: Long): Int
    external fun openPrivateEvidenceFile(dirPath: String, fileName: String): Int
    external fun writeAllFd(fd: Int, data: ByteArray, len: Int): Int
    external fun fsyncFd(fd: Int): Int
    external fun readPrivateKeyFile(path: String): ByteArray
}
