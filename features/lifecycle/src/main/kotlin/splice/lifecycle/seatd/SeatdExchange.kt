package splice.lifecycle.seatd

import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

internal class SeatdExchangeFailed(val why: String, cause: Throwable? = null) : IOException(why, cause)

/** The jar carries only a first-party JNI binding for the directory exchange. Load it on replacement only. */
internal object SeatdExchange {
    private var loaded = false

    fun swap(next: Path, live: Path, work: Path, platform: SeatdPlatform) {
        val error = invokeExchange(next, live, work, platform)
        if (error != 0) throw SeatdExchangeFailed("The filesystem refused the directory exchange (errno $error)")
    }

    private fun invokeExchange(next: Path, live: Path, work: Path, platform: SeatdPlatform): Int = try {
        load(work, platform)
        exchange(pathBytes(next), pathBytes(live))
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
}
