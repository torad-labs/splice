// NEW: the two sha256-hex-prefix id derivations. Split out of ResponsesRequestBuilder.kt
// (2026-08-17, concentration campaign): it already has a real external consumer
// (ResponsesProvider.kt:54) and is a self-contained derivation with its own constants. Every
// member kept its identical name and argument list.
package splice.dialect.responses.request

import splice.core.util.Utf8Wire
import splice.core.wire.AnthropicRequest
import splice.core.wire.TextBlock
import splice.dialect.responses.reasoning.ResponsesHistoryCursor
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The two sha256-hex-prefix id derivations. A type rather than the file-level functions they used to
 * be (Kotlin main sources carry no top-level functions); both members keep their old name and
 * argument list, so a call site only gained a receiver.
 */
internal class ResponsesStableIds {

    /** Storage ignores text block seams and includes image-only openers. It never changes prompt_cache_key. */
    fun reasoningStorageKey(body: AnthropicRequest): String? {
        val first = body.messages.firstOrNull { it.role == "user" } ?: return null
        val cursor = ResponsesHistoryCursor()
        first.content.forEach { cursor.append(first.role, it) }
        return cursor.history.key.takeIf { cursor.history.offset > 0 }?.substringAfterLast(':')?.let { "splice-r-$it" }
    }

    /** Codex-parity cache key: sha256 of the FIRST user message's text, stable per conversation. */
    public fun stablePromptCacheKey(body: AnthropicRequest): String? {
        val first = body.messages.firstOrNull { it.role == "user" } ?: return null
        val text = first.content.filterIsInstance<TextBlock>()
        if (text.isEmpty() || text.singleOrNull()?.text?.isEmpty() == true) return null
        val md = SHA256.get()
        md.reset()
        val utf8 = Utf8Wire(DigestOutputStream(OutputStream.nullOutputStream(), md))
        text.forEachIndexed { index, block ->
            if (index > 0) utf8.write("\n")
            utf8.write(block.text)
        }
        utf8.drain()
        val digest = md.digest()
        // Only the first HASH_PREFIX_BYTES bytes → 32 hex chars ("splice-" + 32).
        return "splice-" + HexFormat.of().formatHex(digest, 0, HASH_PREFIX_BYTES)
    }

    /** CHANGE 2's call_id (cache-prefix stability, 2026-07-25): a pure function of the tool NAME
     *  alone — same sha256-hex-prefix idiom as [stablePromptCacheKey] just above, so a deferred
     *  tool's declaration pair carries the identical call_id on every turn it is replayed on (no
     *  transcript position, no counters, no randomness — any of those would reintroduce the exact
     *  cache bust this feature exists to fix). */
    internal fun stableToolSearchCallId(toolName: String): String {
        val md = SHA256.get()
        md.reset()
        val digest = md.digest(toolName.toByteArray(Charsets.UTF_8))
        return CALL_ID_PREFIX + HexFormat.of().formatHex(digest, 0, CALL_ID_PREFIX_BYTES)
    }
}

// why: 16 SHA-256 bytes format to 32 hex chars ("splice-" + 32), matching codex's prompt_cache_key prefix.
private const val HASH_PREFIX_BYTES = 16

// FILE SCOPE ON PURPOSE: MessageDigest is not thread-safe; a ThreadLocal avoids the provider lookup
// per turn without sharing. As a member it would be re-created per builder instance.
private val SHA256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

private const val CALL_ID_PREFIX = "ts_decl_"

// why: 12 SHA-256 bytes format to 24 hex chars ("ts_decl_" + 24) for stable tool_search call ids.
private const val CALL_ID_PREFIX_BYTES = 12
