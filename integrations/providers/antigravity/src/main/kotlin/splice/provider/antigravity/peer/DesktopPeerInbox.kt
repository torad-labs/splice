// NEW: desktop-antigravity peer inbox port (docs/specs/desktop-antigravity.md). Lets `splice desktop acp` open an
// owner-only peer UDS inbox when a Desktop session starts, advertise it in `<config>/sessions/<pid>.json`, and feed
// cross-session messages directly into DesktopSession and agy's `session/prompt`.
package splice.provider.antigravity.peer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

/** How [DesktopSession] disposed of one inbound peer message, returned as a PeerWire receipt. */
public sealed class DesktopPeerOutcome {
    /** Replayed into Desktop and forwarded to agy's `session/prompt`. */
    public data object Delivered : DesktopPeerOutcome()

    /** Not delivered to agy, with the reason reported in the `dropped` receipt. */
    public data class Dropped(public val detail: String) : DesktopPeerOutcome()
}

/** One inbound peer message for DesktopSession to replay and forward to agy. [outcome] is settled once: by the session
 *  that took it, or by the inbox when the session ended without taking it. */
public class DesktopPeerMessage(public val content: String) {
    public val outcome: CompletableDeferred<DesktopPeerOutcome> = CompletableDeferred()

    /** Builds the Desktop stream-json `user` frame for this peer message under [uuid] and [body]. */
    public fun userFrame(uuid: String, body: JsonElement): JsonObject = buildJsonObject {
        put("type", "user")
        putJsonObject("message") {
            put("role", "user")
            put("content", body)
        }
        put("parent_tool_use_id", JsonNull)
        put("priority", "next")
        put("uuid", uuid)
    }
}

/** A live in-process peer inbox bound to a Desktop Antigravity session. */
public interface DesktopPeerInbox : AutoCloseable {
    /** Absolute path of the bound UDS socket advertised as `messagingSocketPath`, or null if unavailable. */
    public val socketPath: String?

    /** Host pid domain advertised beside `procStart`, or null when unavailable. */
    public val pidDomain: String?

    /** Kernel process start time advertised as `procStart` (Linux `/proc` or macOS `ps`), or null. */
    public val procStart: String?

    /** The peer messages the session has not taken yet, in the order they came. One stays here while the session
     *  answers. */
    public val incoming: ReceiveChannel<DesktopPeerMessage>
}

/** Opens a [DesktopPeerInbox] for one Desktop Antigravity session once its session id and config folder are known. */
public fun interface DesktopPeerInboxFactory {
    public fun open(
        configDir: Path,
        pid: Long,
        sessionId: String,
        scope: CoroutineScope,
    ): DesktopPeerInbox?
}

/** Optional peer inbox and outbound peer environment wired into DesktopAcp.run. */
public data class DesktopPeerWiring(
    public val inbox: DesktopPeerInboxFactory? = null,
    public val childEnv: Map<String, String> = emptyMap(),
    val mcpServers: JsonObject = JsonObject(emptyMap()),
    val forwardLaunchOptions: Boolean = true,
)
