// NEW: trace cost (Dec 24, 2026). An upstream request's digest is taken of the bytes it was sent as. The trace encoded
// the whole body to UTF-8 a second time only to hash it, most of what recording a request cost the turn's own thread.
package splice.core.util

import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

/** The SHA-256 of a text's UTF-8 bytes, in hex: what `sha256sum` prints for the bytes a body goes out as. */
public class Utf8Digest {
    private val sha256 = MessageDigest.getInstance("SHA-256")

    /** Of [text], encoded into the digest through one reused chunk ([Utf8Wire]), so a body of tens of megabytes is
     *  never copied to be hashed. */
    public fun of(text: String): String {
        val utf8 = Utf8Wire(DigestOutputStream(OutputStream.nullOutputStream(), sha256))
        utf8.write(text)
        utf8.drain()
        return HexFormat.of().formatHex(sha256.digest())
    }

    /** Of a text already encoded as [utf8]. */
    public fun of(utf8: ByteArray): String = HexFormat.of().formatHex(sha256.digest(utf8))
}
