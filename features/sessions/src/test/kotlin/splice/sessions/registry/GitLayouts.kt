package splice.sessions.registry

import java.nio.file.Files
import java.nio.file.Path

/** The files git writes for a checkout, for the tests that place a folder in its repository. */
internal object GitLayouts {
    /** A linked worktree of the main checkout [of], at [at], under the [name] git keeps it by. */
    fun worktree(of: Path, at: Path, name: String): Path {
        val own = Files.createDirectories(of.resolve(".git/worktrees/$name"))
        Files.writeString(own.resolve("commondir"), "../..\n")
        Files.createDirectories(at)
        Files.writeString(at.resolve(".git"), "gitdir: $own\n")
        return at
    }
}
