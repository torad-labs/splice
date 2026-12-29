// NEW: where a mode keeps what it needs per session (modes/README.md, "The contract"): one file per session under
// splice's state folder, <state>/modes/<mode>/<session>.json, written atomically (temp file, then rename) before the
// call's answer goes back, so a restarted daemon reads it back.
package splice.modeshost

import splice.core.util.HandledFailures
import splice.modes.api.ModeStore
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Mode [mode]'s store under [stateDir]. */
internal class FileModeStore(stateDir: Path, mode: String) : ModeStore {
    private val dir = stateDir.resolve(STORE_DIR).resolve(mode)

    override fun read(session: String): String? {
        val path = file(session)
        if (!Files.exists(path)) return null
        return try {
            Files.readString(path)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("modes.store.read_vanished", failure)
            null
        }
    }

    override fun write(session: String, text: String) {
        SecureFile.writeAtomic0600(file(session), text)
    }

    /** The session's file, which no other session has: its id, every character outside letters, digits, `-` and `_`
     *  written as `%` and its four hex digits, and a lone `%` for an empty id. */
    private fun file(session: String): Path {
        val name = session.replace(UNSAFE) { unsafe ->
            unsafe.value.map { "%" + it.code.toString(HEX).padStart(HEX_DIGITS, '0') }.joinToString("")
        }
        return dir.resolve(name.ifEmpty { "%" } + ".json")
    }
}

private const val STORE_DIR = "modes"
private const val HEX = 16
private const val HEX_DIGITS = 4
private val UNSAFE = Regex("[^A-Za-z0-9_-]")
