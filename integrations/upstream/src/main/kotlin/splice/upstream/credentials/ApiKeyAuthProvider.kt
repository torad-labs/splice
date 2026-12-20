// NEW: generic api-key auth for OpenAI-platform + any OpenAI-compatible vendor. Key from env, a
// file (bare line or {"api_key":...}), or the shared KeyStore (~/.config/splice/keys.toml) — in
// that precedence order. No refresh (api keys don't expire like OAuth); refresh() returns the
// same key. Shared by OpenAiChatProvider and an openai-platform Responses provider.
// NO-EXPIRY-EXEMPT[2026-09-21]: an api key is a static secret with no expiry field and no refresh
// endpoint — refresh() returns the same key by design, so a synthesized ceiling would expire a
// credential that cannot be renewed and buy nothing.
package splice.upstream.credentials

import splice.core.auth.AuthDescription
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.DaemonLog
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import java.nio.file.Path
import java.security.MessageDigest

// why: keys longer than eight characters show four at each end; shorter keys are only marked as set.
private const val MASK_MIN = 8

// why: four characters at each end identify a key without exposing its body.
private const val MASK_KEEP = 4

// why: four bytes of the digest tell one key from the next it replaced, and are far too few to say anything of the key.
private const val FINGERPRINT_BYTES = 4

public class ApiKeyAuthProvider(
    private val envVar: String,
    private val keyFile: Path? = null,
    private val envReader: EnvReader = EnvReader(System::getenv),
    // Resolved once at construction (daemon restart moves it); the FILE is re-read per call, so
    // a `splice key set` lands on the very next request without a restart. Tests inject a hermetic
    // store — the default points at the operator's real ~/.config/splice/keys.toml.
    private val keyStore: KeyStore = KeyStore(KeyStorePath.defaultPath(envReader)),
    /** Daemon log sink (Main.persistentLogger): writes BOTH stderr and daemon.log, which is what
     *  /mgmt/logs tails. A bare System.err.println reaches stderr ONLY, so its line never appears in
     *  the log endpoint — the failure you most want to read is the one you cannot (wall
     *  kt-no-println, 2026-07-27). Defaults through DaemonLog to the sink Main installs; tests that
     *  need isolation inject their own sink. */
    private val log: LogSink = LogSink(DaemonLog::write),
) : RefreshableAuthProvider {
    private val chain = ApiKeyChain(envVar, keyFile, envReader, keyStore, log)

    override suspend fun credentials(): Credentials? = resolveKey()?.let { Credentials.ApiKey(it.value) }

    override suspend fun refresh(): Credentials? = credentials()

    override fun observedCredentialKey(): String? = resolveKey()?.value?.let {
        CredentialKey.fromCredentials(Credentials.ApiKey(it))
    }

    /** Non-suspend presence peek for launch-time decisions (the SessionStart advertiser is
     *  installed only while this is false). Same read chain as credentials(). */
    public fun hasKeyNow(): Boolean = resolveKey() != null

    /** The key as configured right now, for a boot-time probe that runs before any turn (v0.4.0 §10). */
    public fun keyNow(): String? = resolveKey()?.value

    override suspend fun describe(): AuthDescription {
        val resolved = resolveKey()
        val key = resolved?.value
        return AuthDescription(
            present = key != null,
            kind = "api-key",
            fields = buildMap {
                put("env_var", envVar)
                // Path only, never contents: a file-configured head can be told its key file is the
                // fix instead of an env var that was never the mechanism.
                keyFile?.let { put("key_file", it.toString()) }
                put("key_source", resolved?.source?.wire ?: KEY_MISSING)
                key?.let {
                    val m = if (it.length > MASK_MIN) "${it.take(MASK_KEEP)}…${it.takeLast(MASK_KEEP)}" else "set"
                    put("api_key_masked", m)
                    put("key_fingerprint", fingerprint(it))
                }
            },
        )
    }

    // A key is told apart from the one it replaced by a short digest of its value, never the value: the first four
    // bytes of its SHA-256 (console BUILD row "a key is its own account", Oct 8).
    private fun fingerprint(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(FINGERPRINT_BYTES)
            .joinToString("") { "%02x".format(it) }

    private fun resolveKey(): ResolvedApiKey? = chain.resolve()
}

/** `key_source` when no link of the chain supplies a key. */
private const val KEY_MISSING = "missing"
