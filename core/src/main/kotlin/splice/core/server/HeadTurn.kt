package splice.core.server

import kotlin.time.Duration

/** One request for a head: its [path] under the head (`/v1/messages?beta=true`), what the listener that relays it
 *  says about it in headers of its own ([named]), such as the upstream the caller's person prefers, how often its
 *  client is sent a [keepalive] while a streamed answer is silent (null: never, and the client waits on the head),
 *  the caller's headers the listener keeps to itself ([held], lowercase names), which the head is never handed, and
 *  how long a streamed answer may fall silent after its first word before it is ended with an error event
 *  ([streamIdleMs]; 0: however long). */
public data class HeadTurn(
    val head: SharedHead,
    val path: String,
    val named: Map<String, String> = emptyMap(),
    val keepalive: Duration? = null,
    val held: Set<String> = emptySet(),
    val streamIdleMs: Long = 0L,
)
