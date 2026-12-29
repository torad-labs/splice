package splice.storage.process

import java.nio.file.DirectoryStream
import java.nio.file.Path

/** Claude Code's session registrations by name: it writes `<pid>.json`, and other programs keep JSON of their own in
 *  the same folder. On Dec 22, 2026 those were 2,480 of the 2,521 files on the operator's machine. Reading each one
 *  took a fifth of the daemon's CPU, and `splice sessions` listed each one as an ended session. */
public object SessionRegistrationFiles : DirectoryStream.Filter<Path> {
    /** The pid [file] is named for, or null when its name is not a registration's. */
    public fun pid(file: Path): Long? {
        val name = file.fileName.toString()
        return name.removeSuffix(".json").toLongOrNull()?.takeIf { it > 0 && name == "$it.json" }
    }

    override fun accept(file: Path): Boolean = pid(file) != null
}
