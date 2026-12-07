package splice.lifecycle.seatd

import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

internal class SeatdExchangeFailed(val why: String, cause: Throwable? = null) : IOException(why, cause)

/** First-party JNI binding for kernel-atomic directory exchange (`RENAME_SWAP` / `RENAME_EXCHANGE`) and kernel-atomic
 *  no-replace rename (`RENAME_EXCL` / `RENAME_NOREPLACE`). */
public object SeatdExchange {
    private var loaded = false

    internal fun swap(next: Path, live: Path, work: Path, platform: SeatdPlatform) {
        val error = invokeNative(work, platform) { exchange(pathBytes(next), pathBytes(live)) }
        if (error != 0) throw SeatdExchangeFailed("The filesystem refused the directory exchange (errno $error)")
    }

    /** Atomically renames [from] to [to] without replacing any existing file, symlink, or (even empty) directory.
     *  Extracts the packaged native library into the caller's owner-only [work] directory on first use; throws
     *  [FileAlreadyExistsException] when [to] already exists, and [IOException] on any other error. */
    public fun moveNoReplace(from: Path, to: Path, work: Path) {
        val error = invokeNative(work, SeatdPlatform()) { noReplace(pathBytes(from), pathBytes(to)) }
        when (error) {
            0 -> Unit
            NO_REPLACE_COLLISION -> throw FileAlreadyExistsException(to.toString())
            else -> throw SeatdExchangeFailed("The filesystem refused atomic no-replace rename (errno $error)")
        }
    }

    private inline fun invokeNative(work: Path, platform: SeatdPlatform, call: () -> Int): Int = try {
        load(work, platform)
        call()
    } catch (failure: LinkageError) {
        throw SeatdExchangeFailed("The packaged directory-exchange library could not be loaded", failure)
    } catch (failure: IllegalCallerException) {
        throw SeatdExchangeFailed("The Java runtime denied native access for directory exchange", failure)
    }

    @Synchronized
    private fun load(work: Path, platform: SeatdPlatform) {
        if (loaded) return
        val name = System.mapLibraryName("splice_exchange")
        val resource = "/seatd-exchange/${platform.key()}/$name"
        val library = work.resolve(name)
        val bytes = javaClass.getResourceAsStream(resource)
            ?: throw SeatdExchangeFailed("This Splice does not include its directory-exchange library ($resource)")
        bytes.use { Files.copy(it, library) }
        System.load(library.toAbsolutePath().toString())
        loaded = true
    }

    // Unix paths use the filesystem encoding, not JNI modified UTF-8 (notably for supplementary characters).
    private fun pathBytes(path: Path): ByteArray {
        val encoding = Charset.forName(System.getProperty("sun.jnu.encoding"))
        return (path.toAbsolutePath().toString() + '\u0000').toByteArray(encoding)
    }

    private external fun exchange(from: ByteArray, to: ByteArray): Int

    private external fun noReplace(from: ByteArray, to: ByteArray): Int
}

// why: negative sentinel outside positive POSIX errnos so JNI distinguishes EEXIST collision from other errors.
private const val NO_REPLACE_COLLISION = -1
