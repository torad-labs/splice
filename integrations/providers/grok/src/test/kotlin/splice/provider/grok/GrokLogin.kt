package splice.provider.grok

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.auth.Credentials
import java.nio.file.Files
import java.nio.file.Path

/** Writes `.grok/auth.json` in [dir] as the grok CLI leaves it, with a field of its own and, unless [expiresAtMs] is
 *  null, a top-level `expires`. */
internal fun authFile(
    dir: Path,
    access: String = "grok-access",
    refresh: String = "grok-refresh",
    expiresAtMs: Long? = null,
): Path {
    val file = dir.resolve(".grok").resolve("auth.json")
    Files.createDirectories(file.parent)
    val expires = expiresAtMs?.let { """"expires":$it,""" }.orEmpty()
    Files.writeString(
        file,
        """{"tokens":{"access_token":"$access","refresh_token":"$refresh"},
            $expires"cli_field":"keep-me"}""",
    )
    return file
}

internal fun bearerToken(creds: Credentials?): String {
    assertTrue(creds is Credentials.Bearer)
    return (creds as Credentials.Bearer).token
}
