// NEW: the ONE env -> key file -> KeyStore read chain shared by ApiKeyAuthProvider and StoredCredential.
package splice.upstream.credentials

import splice.core.auth.ApiKeyFile
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Which link of the env -> file -> store chain supplies a key. */
public enum class ApiKeySource(public val wire: String) {
    ENVIRONMENT("environment"),
    FILE("file"),
    STORE("store"),
}

/** One resolved key and the link that supplied it; [toString] never prints the key. */
public data class ResolvedApiKey(public val value: String, public val source: ApiKeySource) {
    override fun toString(): String = "ResolvedApiKey(source=$source)"
}

/** Reads an api key in the order every head reads it: environment, key file, splice key store. */
public class ApiKeyChain(
    private val envVar: String,
    private val keyFile: Path? = null,
    private val env: EnvReader = EnvReader(System::getenv),
    private val keyStore: KeyStore = KeyStore(KeyStorePath.defaultPath(env)),
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    public fun resolve(): ResolvedApiKey? {
        val fromEnv = env(envVar)?.takeIf { it.isNotBlank() }
        if (fromEnv != null) return ResolvedApiKey(fromEnv, ApiKeySource.ENVIRONMENT)
        keyFile?.let { file -> readKeyFile(file)?.let { return ResolvedApiKey(it, ApiKeySource.FILE) } }
        return keyStore.read(envVar)?.let { ResolvedApiKey(it, ApiKeySource.STORE) }
    }

    // DIRECT read, no Files.exists pre-gate (DR-57): NoSuchFileException is the only positive evidence
    // of absence; exists(NOFOLLOW) only disambiguates a caught NoSuch (a dangling symlink).
    private fun readKeyFile(file: Path): String? =
        Cancellables.runCatchingCancellable { ApiKeyFile.key(Files.readString(file)) }.getOrElse { failure ->
            val genuinelyAbsent = failure is NoSuchFileException &&
                !Files.exists(file, LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent) {
                log(
                    "[api-key-auth] failed to read $file: ${SafeFailureText.render(failure)}; " +
                        "treating as no key configured",
                )
            }
            null
        }
}
