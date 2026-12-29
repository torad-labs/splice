// Replaces a program people run, such as the launcher or a hub program, by a sibling temp copy and one rename: it is
// never half written, and a process running the old file keeps it.
package splice.lifecycle.upgrade

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object LiveFile {
    fun replace(from: Path, to: Path) {
        val tmp = to.resolveSibling(".${to.fileName}.upgrade-${ProcessHandle.current().pid()}-${System.nanoTime()}.tmp")
        try {
            Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
