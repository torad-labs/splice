package splice.desktop.steer

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

internal const val SIGNED_STEER_VERSION: String = "splice-cowork/v1"

internal const val STEER_PUBLIC_KEY_NAME: String = "torad-code.pub"

internal const val STEER_ID_PATTERN: String = "^[\\w.-]{1,96}$"

private const val CLAUDE_PROFILE_DIR: String = "Claude-3p"
private const val SESSION_DIRECTORY = "local-agent-mode-sessions"
private const val LOCAL_PREFIX = "local_"
private const val SESSION_WALK_DEPTH: Int = 3
private const val DP_SUFFIX_LENGTH: Int = 28

/** Default locations for the pinned Torad Code Ed25519 public key and Desktop session metadata. */
public class SignedSteerPaths(
    private val stateDir: Path,
    private val xdgConfigHome: Path,
) {
    public fun keyPaths(): List<Path> = listOf(
        stateDir.resolve(STEER_PUBLIC_KEY_NAME),
        xdgConfigHome.resolve("claude-splice").resolve(CLAUDE_PROFILE_DIR)
            .resolve("splice-wake")
            .resolve(STEER_PUBLIC_KEY_NAME),
        xdgConfigHome.resolve(CLAUDE_PROFILE_DIR).resolve("splice-wake").resolve(STEER_PUBLIC_KEY_NAME),
    )

    /** True when at least one pinned `torad-code.pub` key file exists on disk. */
    public fun hasPublicKey(): Boolean = keyPaths().any { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }

    public fun desktopProfiles(): List<Path> = listOf(
        xdgConfigHome.resolve("claude-splice").resolve(CLAUDE_PROFILE_DIR),
        xdgConfigHome.resolve(CLAUDE_PROFILE_DIR),
    )

    /** Returns [target] plus any matching local/CLI session IDs resolved from Desktop's local session records. */
    public fun resolveAliases(target: String): Set<String> {
        val out = linkedSetOf(target)
        when {
            target.startsWith(LOCAL_PREFIX) -> addLocalAliases(target, out)
            target.startsWith("dp-") -> addDesktopPeerAliases(target, out)
        }
        return out
    }

    /** Exactly one Desktop record. Never search by a short ID, follow a link or select between profiles. */
    internal fun projectFile(target: String): Path? = desktopProfiles().flatMap { profile ->
        val root = profile.resolve(SESSION_DIRECTORY)
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return@flatMap emptyList()
        Files.walk(root, SESSION_WALK_DEPTH).use { files ->
            files.filter { it.fileName.toString() == "$target.json" }
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .limit(2)
                .toList()
        }
    }.singleOrNull()

    /** Re-read the unique record. A stale alias or a second profile never authorizes an interrupt. */
    internal fun boundFile(target: String, session: String): Path? {
        if (!target.startsWith(LOCAL_PREFIX)) return null
        val file = projectFile(target) ?: return null
        val obj = JsonScalars.strictObjectOrNull(Json, Files.readString(file)) ?: return null
        if (JsonScalars.str(obj, "sessionId") != target) return null
        return file.takeIf { JsonScalars.str(obj, "cliSessionId") == session }
    }

    /** Only overlapping polls pay for a reverse lookup. A sibling cannot evict a live registered owner. */
    internal fun canReplace(session: String, previous: ProjectPoll?, incoming: ProjectPoll?): Boolean {
        if (previous == null) return true
        return desktopProfiles().none { profile ->
            val root = profile.resolve(SESSION_DIRECTORY)
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return@none false
            Files.walk(root, SESSION_WALK_DEPTH).use { files ->
                files.filter {
                    val name = it.fileName.toString()
                    name.startsWith(LOCAL_PREFIX) && name.endsWith(".json")
                }
                    .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                    .filter { readCliSessionId(it) == session }
                    .anyMatch { previous.owns(it, session) && incoming?.owns(it, session) != true }
            }
        }
    }

    private fun addLocalAliases(target: String, out: MutableSet<String>) {
        val filename = "$target.json"
        for (profile in desktopProfiles()) {
            val sessionsRoot = profile.resolve(SESSION_DIRECTORY)
            if (!Files.isDirectory(sessionsRoot, LinkOption.NOFOLLOW_LINKS)) continue
            val cliId = findCliSessionId(sessionsRoot, filename)
            if (cliId != null) out += cliId
        }
    }

    private fun addDesktopPeerAliases(peer: String, out: MutableSet<String>) {
        for (profile in desktopProfiles()) {
            val sessionsRoot = profile.resolve(SESSION_DIRECTORY)
            if (!Files.isDirectory(sessionsRoot, LinkOption.NOFOLLOW_LINKS)) continue
            findDesktopPeerIds(sessionsRoot, peer, out)
        }
    }

    private fun findDesktopPeerIds(sessionsRoot: Path, peer: String, out: MutableSet<String>) {
        Files.walk(sessionsRoot, SESSION_WALK_DEPTH).use { stream ->
            stream.toList()
                .filter { path ->
                    val name = path.fileName?.toString().orEmpty()
                    name.startsWith(LOCAL_PREFIX) && name.endsWith(".json") &&
                        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                }
                .forEach { path -> matchDesktopPeerFile(path, peer, out) }
        }
    }

    private fun matchDesktopPeerFile(path: Path, peer: String, out: MutableSet<String>) {
        val obj = JsonScalars.strictObjectOrNull(Json, Files.readString(path)) ?: return
        val spaceId = obj["spaceId"] ?: return
        val suffix = UUID.nameUUIDFromBytes("$path:$spaceId".toByteArray())
            .toString()
            .replace("-", "")
            .take(DP_SUFFIX_LENGTH)
        if ("dp-$suffix" != peer) return
        JsonScalars.str(obj, "sessionId")?.takeIf(String::isNotBlank)?.let(out::add)
        JsonScalars.str(obj, "cliSessionId")?.takeIf(String::isNotBlank)?.let(out::add)
    }

    private fun findCliSessionId(sessionsRoot: Path, filename: String): String? =
        Files.walk(sessionsRoot, SESSION_WALK_DEPTH).use { stream ->
            stream.toList()
                .filter { it.fileName?.toString() == filename && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .firstNotNullOfOrNull(::readCliSessionId)
        }

    private fun readCliSessionId(path: Path): String? {
        val obj = JsonScalars.strictObjectOrNull(Json, Files.readString(path)) ?: return null
        return JsonScalars.str(obj, "cliSessionId")?.takeIf(String::isNotBlank)
    }
}

/** Verifies Ed25519 signatures matching `tools/cowork/main.ts` (`splice-cowork/v1`). */
public class SignedSteerVerifier(
    private val keyPaths: List<Path>,
) {
    private val idRegex = Regex(STEER_ID_PATTERN)
    private val listSerializer = ListSerializer(String.serializer())

    public fun isValidId(id: String): Boolean = idRegex.matches(id)

    /** Returns true iff [signatureBase64] is a valid Ed25519 signature over `["splice-cowork/v1", target, id, text]`
     *  under at least one pinned SPKI public key present in [keyPaths]. */
    public fun verify(target: String, id: String, text: String, signatureBase64: String): Boolean {
        if (!hasValidInputs(target, id, text, signatureBase64)) return false
        return verifyFields(listOf(SIGNED_STEER_VERSION, target, id, text), signatureBase64)
    }

    internal fun verifyFields(fields: List<String>, signatureBase64: String): Boolean {
        val sigBytes = decodeBase64(signatureBase64) ?: return false
        val payload = Json.encodeToString(listSerializer, fields).toByteArray(Charsets.UTF_8)
        val keys = loadPublicKeys()
        return keys.any { key -> verifyWithKey(key, payload, sigBytes) }
    }

    private fun hasValidInputs(target: String, id: String, text: String, signatureBase64: String): Boolean =
        target.isNotBlank() && isValidId(id) && text.isNotBlank() && signatureBase64.isNotBlank()

    private fun loadPublicKeys(): List<PublicKey> {
        val factory = KeyFactory.getInstance("Ed25519")
        return keyPaths
            .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
            .mapNotNull { path -> loadSingleKey(factory, path) }
    }

    private fun loadSingleKey(factory: KeyFactory, path: Path): PublicKey? = try {
        decodePem(Files.readString(path))?.let { der -> factory.generatePublic(X509EncodedKeySpec(der)) }
    } catch (failure: GeneralSecurityException) {
        HandledFailures.record("desktop.steer.key_decode", failure)
        null
    } catch (failure: IOException) {
        HandledFailures.record("desktop.steer.key_read", failure)
        null
    }

    private fun verifyWithKey(key: PublicKey, payload: ByteArray, signature: ByteArray): Boolean =
        try {
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(payload)
            verifier.verify(signature)
        } catch (failure: GeneralSecurityException) {
            HandledFailures.record("desktop.steer.verify", failure)
            false
        }

    private fun decodePem(pem: String): ByteArray? {
        val body = pem.lines()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")
        return if (body.isEmpty()) null else decodeBase64(body)
    }

    private fun decodeBase64(value: String): ByteArray? =
        try {
            Base64.getDecoder().decode(value.trim())
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("desktop.steer.base64", failure)
            null
        }
}
