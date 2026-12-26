package splice.upstream.codemode

import splice.core.util.HandledFailures
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.LinkedHashMap
import java.util.Locale

// why: Match codex-utils-audio's AUDIO_DURATION_CACHE_SIZE = 128; keys retain digests rather than audio URLs.
private const val NATIVE_AUDIO_CACHE_SIZE: Int = 128

// why: codex-utils-audio decodes at most MAX_PROMPT_AUDIO_INPUT_BYTES = 50 MiB, compared as base64 text.
private const val NATIVE_AUDIO_MAX_BASE64: Int = (50 * 1024 * 1024 + 2) / 3 * 4

// why: A recording named by file id has no readable length, so codex-utils-audio charges the twenty minutes
// Responses accepts at most, at ten tokens a second.
private const val NATIVE_AUDIO_FILE_TOKENS: Long = 20 * 60 * 10L

/** Codex audio estimate: ten tokens per second of audio, or the UTF-8 URL estimate when its length is unreadable. */
internal object NativeCodeModeAudio {
    private val cache = object : LinkedHashMap<String, Long>(NATIVE_AUDIO_CACHE_SIZE, 1f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > NATIVE_AUDIO_CACHE_SIZE
    }

    public fun tokens(audioUrl: String): Long {
        val key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(audioUrl.encodeToByteArray()))
        synchronized(cache) { cache[key]?.let { return it } }
        val count = duration(audioUrl)?.tokens() ?: NativeCodeModeTruncation.tokens(audioUrl)
        synchronized(cache) { cache[key] = count }
        return count
    }

    fun fileTokens(): Long = NATIVE_AUDIO_FILE_TOKENS

    private fun duration(url: String): NativeAudioTime? {
        val decoded = decode(url) ?: return null
        val data = NativeAudioBytes(decoded.second)
        return when (decoded.first) {
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> NativeWaveDuration.read(data)
            "audio/mpeg", "audio/mp3" -> NativeMpegDuration.read(data)
            "audio/mp4", "audio/m4a", "audio/x-m4a" -> NativeMp4Duration.read(data)
            "audio/ogg" -> NativeOggDuration.read(data)
            "audio/webm" -> NativeWebmDuration.read(data)
            else -> null
        }
    }

    private fun decode(url: String): Pair<String, ByteArray>? {
        val comma = url.indexOf(',')
        if (comma < 0 || !url.startsWith("data:", ignoreCase = true)) return null
        val metadata = url.substring("data:".length, comma).split(';')
        val encoded = metadata.drop(1).any { it.equals("base64", ignoreCase = true) }
        if (!encoded || url.length - comma - 1 > NATIVE_AUDIO_MAX_BASE64) return null
        return try {
            metadata.first().lowercase(Locale.ROOT) to Base64.getDecoder().decode(url.substring(comma + 1))
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("upstream.codemode_audio.decode", failure)
            null
        }
    }
}
