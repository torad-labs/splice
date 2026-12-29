package splice.sessions.peerhost.codex

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.JsonObject
import splice.sessions.peer.codex.CodexThread

/** The thread identity field shared by app-server requests and normalized lifecycle notifications. */
internal const val CODEX_THREAD_ID_FIELD: String = "threadId"

/** The lifecycle notifications: a thread's status changed, and a thread closed. */
internal const val THREAD_STATUS_CHANGED: String = "thread/status/changed"
internal const val THREAD_CLOSED: String = "thread/closed"

/** A connection to the client that owns a loaded thread, including its lifecycle. */
internal interface CodexLiveThread : CodexThread {
    public val notifications: ReceiveChannel<CodexEvent>

    public suspend fun read(): String

    public suspend fun greet(): CodexGreeting

    public fun mine(params: JsonObject?): Boolean

    public fun close()
}
