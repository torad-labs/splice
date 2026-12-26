// NEW: desktop-door (docs/specs/desktop-door.md, decision 6). The desktop key: the one key Claude Desktop's own
// environment holds, which every command in a Code tab session can read, so it opens the door and nothing else. It is
// a proof, never a credential: the door checks it and sends the head its own turn key in its place. Kept in splice's
// state folder, owner-only, minted at first use, and replaced only by `splice desktop rotate-key`; `splice rotate-key`
// replaces the management key and never this one. The file-held key, and its SH-12 rule (a file that is there but
// can't be used is said in the log before a new key is made), is [FileHeldKey], shared with the management key.
package splice.desktop.record

import splice.client.desktop.DESKTOP_KEY_PREFIX
import splice.core.util.LogSink
import splice.storage.config.FileHeldKey
import java.nio.file.Path

public class DesktopKey(file: Path, log: LogSink) {
    private val held = FileHeldKey(
        file = file,
        prefix = DESKTOP_KEY_PREFIX,
        tag = "desktop",
        consequence = "the desktop key Claude Desktop held is refused; its credential helper gives it the new one " +
            "within five minutes",
        log = log,
    )

    /** The key the door opens to, minted into its file the first time there is none. */
    public fun get(): String = held.get()

    /** A new key in place of the old one, which is refused from now on. */
    public fun replace(): String = held.replace()

    /** Whether [header] presents this key as a bearer, compared in constant time. */
    public fun matchesBearer(header: String?): Boolean = held.matchesBearer(header)
}
