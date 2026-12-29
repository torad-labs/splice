// Two ChatGPT sign-ins on disk: the legacy primary file and one labelled "backup" beside it.
package splice.app.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import splice.core.topology.AuthKind
import splice.oauth.OAuthAccountFiles
import java.nio.file.Files
import java.nio.file.Path

/** Writes both under [tmp] and returns the primary's file, which a provider's auth names. */
internal fun writeCodexAccounts(tmp: Path): Path {
    val primaryFile = tmp.resolve("auth.json")
    Files.writeString(
        primaryFile,
        """{"tokens":{"access_token":"synthetic-primary","account_id":"primary-id"}}""",
    )
    OAuthAccountFiles().writeLabeled(
        AuthKind.ChatgptOAuth,
        primaryFile,
        "backup",
        Json.parseToJsonElement(
            """{"tokens":{"access_token":"synthetic-backup","account_id":"backup-id"}}""",
        ).jsonObject,
    )
    return primaryFile
}
