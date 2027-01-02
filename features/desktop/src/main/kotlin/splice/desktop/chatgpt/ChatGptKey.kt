// NEW: ChatGPT (Splice). The ChatGPT app's key: the one key the app opened by `splice launch chatgpt-desktop` holds,
// given to it by the key command its configuration names (`splice desktop credential chatgpt`), so it opens the
// gateway and nothing else. It is a key of its own, as Claude Desktop's and the terminal's are, so that replacing one
// refuses one client only, and so that this app is not refused while Claude Desktop's switch is off. Kept in splice's
// state folder, owner-only, and minted by whichever reads it first: the daemon, the launch or the key command.
package splice.desktop.chatgpt

import splice.core.util.LogSink
import splice.storage.config.FileHeldKey
import java.nio.file.Path

public class ChatGptKey(file: Path, log: LogSink) {
    private val held = FileHeldKey(
        file = file,
        prefix = CHATGPT_KEY_PREFIX,
        tag = "chatgpt",
        consequence = "the key the ChatGPT app held is refused; the app asks its key command again and gets the " +
            "new one",
        log = log,
    )

    /** The key the gateway opens to, minted into its file the first time there is none. */
    public fun get(): String = held.get()

    /** Whether [header] presents this key as a bearer, compared in constant time. */
    public fun matchesBearer(header: String?): Boolean = held.matchesBearer(header)
}

// What the ChatGPT app's key starts with, so it is told from Claude Desktop's and the terminal's at a glance.
private const val CHATGPT_KEY_PREFIX = "splice-chatgpt-"
