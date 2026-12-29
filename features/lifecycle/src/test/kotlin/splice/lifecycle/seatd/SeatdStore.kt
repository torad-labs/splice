package splice.lifecycle.seatd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.util.EnvReader
import java.nio.file.Path

/** A scratch machine's seatd folders, with spaces in their names, and the installer that works in them. */
internal class SeatdStore(home: Path) {
    val share: Path = home.resolve("share with spaces")
    val bin: Path = home.resolve("local bin")
    val installer = SeatdInstaller(
        EnvReader { key ->
            when (key) {
                "SPLICE_SHARE_DIR" -> share.toString()
                "SPLICE_BIN_DIR" -> bin.toString()
                else -> null
            }
        },
    )

    fun failed(result: SeatdInstaller.Result, kind: SeatdInstaller.Failure, vararg words: String) {
        val failure = assertInstanceOf(SeatdInstaller.Result.Failed::class.java, result)
        assertEquals(kind, failure.kind)
        words.forEach { assertTrue(failure.message.contains(it), failure.message) }
    }
}
