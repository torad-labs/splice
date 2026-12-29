// The folder trust Claude Code records for a home, which decides whether splice loads a project's mods.
package splice.app.mods

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Writes [home]'s .claude.json so it says of each of [projects] whether the person [trusted] it, readable by them
 *  alone as Claude Code keeps it. */
internal fun writeTrusts(home: Path, projects: List<Path>, trusted: Boolean = true) {
    val body = projects.joinToString(",") { "\"$it\":{\"hasTrustDialogAccepted\":$trusted}" }
    val file = home.resolve(".claude.json")
    Files.writeString(file, """{"projects":{$body}}""")
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
}
