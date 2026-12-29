package splice.lifecycle

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** A folder this process may not look into while a test runs. */
public object DeniedFolder {
    public fun <T> within(folder: Path, block: () -> T): T = try {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"))
        block()
    } finally {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
    }
}
