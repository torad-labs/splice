// NEW: native identity and the private standing join are read from the files each command actually uses.
@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package splice.app.auth.claude

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.decodeFromStream
import splice.accounts.claude.ClaudeAccountIdentity
import splice.core.auth.CredentialKey
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

@Serializable
@JsonIgnoreUnknownKeys
private data class NativeCredentialDocument(val claudeAiOauth: NativeToken? = null)

@Serializable
@JsonIgnoreUnknownKeys
private data class NativeToken(val accessToken: String? = null, val expiresAt: Long? = null)

/** An added account's access token and the expiry Claude Code wrote beside it, null when the file names none. */
internal data class ClaudeTokenLease(val token: String, val expiresAtMs: Long?) {
    /** True while the token can still be sent, read as the pool reads the file (ClaudeFolderDocument): a file that
     *  names no expiry holds no credential the pool serves a turn on or renews, so its token is not taken as live. */
    fun alive(now: Long): Boolean = expiresAtMs != null && expiresAtMs > now

    /** True once the expiry the file names has passed. A file that names none never expires, and is never alive. */
    fun expired(now: Long): Boolean = expiresAtMs != null && expiresAtMs <= now

    /** The token is a secret; the expiry is not. */
    override fun toString(): String = "ClaudeTokenLease(<redacted>, expiresAtMs=$expiresAtMs)"
}

/** The digest is an internal join only. The account route receives identity and windows, never this key. */
internal data class ClaudeLoginFacts(
    val present: Boolean,
    val account: ClaudeAccountIdentity?,
    val key: String?,
    val refusal: String? = null,
)

/** Streaming typed reads skip unrelated settings and project histories instead of retaining their JSON trees. */
internal class ClaudeLoginFactsReader(
    private val profiles: ClaudeCredentialProfiles? = null,
    private val profileRefresh: ClaudeIdentityRefresh? = null,
) {
    private val json = Json

    fun read(location: ClaudeLoginLocation): ClaudeLoginFacts {
        val failures = mutableListOf<Throwable>()
        val credential = Cancellables.runCatchingCancellable {
            Files.newInputStream(location.credentials).use { json.decodeFromStream<NativeCredentialDocument>(it) }
        }.onFailure { failures += it }.getOrNull()
        val token = credential?.claudeAiOauth?.accessToken?.takeIf { it.isNotBlank() }
        val identity = token?.let(::identified)
        val failure = failures.firstOrNull { it !is NoSuchFileException }
        val key = token?.let { CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $it")) }
        return ClaudeLoginFacts(
            present = credential != null || Files.exists(location.credentials, java.nio.file.LinkOption.NOFOLLOW_LINKS),
            account = identity,
            key = key,
            refusal = failure?.let { "native Claude login unreadable (${it::class.simpleName})" },
        )
    }

    /** Only a profile verified for this folder's actual token proves its account. Copied settings prove nothing. */
    fun identity(configDir: Path): ClaudeAccountIdentity? = token(configDir)?.let(::identified)

    private fun identified(token: String): ClaudeAccountIdentity? {
        val key = CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")) ?: return null
        val account = profiles?.read(key)
        if (account == null) profileRefresh?.request(key, token)
        return account
    }

    /** An explicit product refresh awaits the same captured credential's profile, never a later file's token. */
    suspend fun refresh(configDir: Path) {
        val token = token(configDir) ?: return
        val key = CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")) ?: return
        profileRefresh?.request(key, token)?.await()
    }

    /** The access token a CONFIG DIR's credential file holds, or null when it holds none that splice can read.
     *  Read at send and probe time only; the value never enters a log, a view or another type. */
    fun token(configDir: Path): String? = lease(configDir)?.token

    /** [token]'s token with the expiry Claude Code wrote beside it, for a caller choosing among added accounts. */
    fun lease(configDir: Path): ClaudeTokenLease? {
        // As identity(), and no fact about a token may reach a log.
        val oauth = decoded<NativeCredentialDocument>(configDir.resolve(CREDENTIALS_JSON))?.claudeAiOauth
        val token = oauth?.accessToken?.takeIf { it.isNotBlank() } ?: return null
        return ClaudeTokenLease(token, oauth.expiresAt)
    }

    /** A stored display alias is metadata only; neither credential files nor stable pool ids are renamed. */
    fun displayName(record: Path): String? =
        // Absent or unreadable alias uses the login's own stable id.
        decoded<ClaudeAccountRecord>(record)?.displayName?.takeIf(String::isNotBlank)

    /** When splice filed the folder [record] sits in, or null when there is no readable record: a folder from before
     *  the record existed, which sorts first for exactly that reason. */
    fun addedAt(record: Path): Long? =
        // No record means filed before the record; it sorts first.
        decoded<ClaudeAccountRecord>(record)?.addedAtEpochMillis

    /** [file] decoded as [T]; null when it cannot be read or does not hold a [T]. */
    private inline fun <reified T> decoded(file: Path): T? {
        if (!Files.exists(file)) return null
        return try {
            Files.newInputStream(file).use { json.decodeFromStream<T>(it) }
        } catch (failure: IOException) {
            HandledFailures.record("auth.claude_login_facts.read_file", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("auth.claude_login_facts.parse_file", failure)
            null
        }
    }
}

// why: the two file names Claude Code itself reads in a config dir. internal, not private: this package's folder
// store and its auth provider read the same two names, and the const law wants one declaration for them.
internal const val CREDENTIALS_JSON = ".credentials.json"
internal const val CLAUDE_JSON = ".claude.json"

/** splice's own record in a per-account folder: when the account was added, which is the pool's default order.
 *  Claude Code neither writes nor reads it, so it carries nothing of the account itself. */
@Serializable
internal data class ClaudeAccountRecord(
    @SerialName(ADDED_AT) val addedAtEpochMillis: Long,
    @SerialName("display_name") val displayName: String? = null,
) {
    fun wire(): String = Json.encodeToString(serializer(), this)
}

// why: the field name in the file, snake_case like the Claude Code documents it sits beside.
private const val ADDED_AT = "added_at"
