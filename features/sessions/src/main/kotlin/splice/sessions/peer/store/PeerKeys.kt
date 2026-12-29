package splice.sessions.peer.store

import splice.core.util.HandledFailures
import splice.sessions.peer.codex.NativeProcess
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

// why: 32 random bytes for the peer key (2.1), base64url without padding, which is 43 characters.
private const val PEER_KEY_BYTES = 32

// why: 32 random bytes as hex for the webhook HMAC secret (3.2).
private const val SECRET_BYTES = 32

// why: tells one webhook's credential files from the last one's; 8 random bytes never repeat over a peer's webhooks.
private const val WEBHOOK_ID_BYTES = 8

internal const val KEY_PREFIX = "splp_"

/** Reads a fresh bearer without letting a stdio connection adopt a different peer registration. */
public class PeerOwnedKeys internal constructor(private val folder: PeerFolder, private val keys: PeerKeys) {
    /** Read the key first, then verify the same active registration generation still owns its hash. */
    public fun read(name: String, sessionId: String, owner: NativeProcess, generation: Long? = null): String? {
        val key = readKeyFile(name) ?: return null
        val file = folder.read(name) ?: return null
        val valid = isActive(file, generation) && owns(file, sessionId, owner)
        return key.takeIf { valid && keys.matches(key, file.key.sha256) }
    }

    private fun readKeyFile(name: String): String? {
        val keyFile = folder.keyFile(name)
        if (!Files.isRegularFile(keyFile)) return null
        return try {
            Files.readString(keyFile).trim()
        } catch (failure: IOException) {
            HandledFailures.record("peer_owned_keys.read", failure)
            null
        }
    }

    private fun isActive(file: PeerFile, generation: Long?): Boolean {
        val stateActive = file.keyState == PeerKeyState.ACTIVE && file.generation >= 1L
        val generationMatches = generation == null || file.generation == generation
        return stateActive && generationMatches
    }

    private fun owns(file: PeerFile, sessionId: String, owner: NativeProcess): Boolean {
        val recorded = file.owner ?: file.codex?.owner
        val registeredOwner = recorded?.let { NativeProcess(it.pid, it.procStart, it.pidDomain) }
        return file.sessionId == sessionId && registeredOwner == owner
    }
}

/** Peer keys and webhook secrets: minted from [random], and a key known to the daemon only by its sha256. */
internal class PeerKeys(private val random: SecureRandom) {
    fun mint(): String = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(PEER_KEY_BYTES))

    fun secret(): String = HexFormat.of().formatHex(bytes(SECRET_BYTES))

    /** The id one webhook's own credential files end in. */
    fun webhookId(): String = HexFormat.of().formatHex(bytes(WEBHOOK_ID_BYTES))

    fun hash(key: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)))

    fun matches(key: String, expectedSha256: String): Boolean {
        if (expectedSha256.isBlank() || !key.startsWith(KEY_PREFIX)) return false
        return MessageDigest.isEqual(
            hash(key).toByteArray(Charsets.UTF_8),
            expectedSha256.toByteArray(Charsets.UTF_8),
        )
    }

    fun nextId(current: String): String = "k${(current.removePrefix("k").toIntOrNull() ?: 0) + 1}"

    private fun bytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }
}
