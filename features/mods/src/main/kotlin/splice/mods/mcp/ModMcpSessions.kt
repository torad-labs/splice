package splice.mods.mcp

import splice.core.auth.ScopedKey
import java.security.MessageDigest
import java.util.UUID

private const val MOD_SESSION_PREFIX = "mod."

/**
 * MCP clients keep their session across a Bun restart. Sign its opaque id for one Mod on this daemon;
 * the Mod never sees the proof. An unknown header grants no identity, just like a stateless call.
 */
public class ModMcpSessions {
    private val secret = UUID.randomUUID().toString()

    public fun open(name: String): String {
        val nonce = UUID.randomUUID().toString()
        return "$MOD_SESSION_PREFIX$nonce.${proof(name, nonce)}"
    }

    public fun identity(name: String, token: String?): String {
        if (token != null && token.startsWith(MOD_SESSION_PREFIX)) {
            val ticket = token.removePrefix(MOD_SESSION_PREFIX)
            val nonce = ticket.substringBefore('.')
            val signature = ticket.substringAfter('.', "").toByteArray()
            if (MessageDigest.isEqual(signature, proof(name, nonce).toByteArray())) return "mcp:$nonce"
        }
        return "mcp:${UUID.randomUUID()}"
    }

    private fun proof(name: String, nonce: String): String = ScopedKey.derive(secret, "$name:$nonce")
}
