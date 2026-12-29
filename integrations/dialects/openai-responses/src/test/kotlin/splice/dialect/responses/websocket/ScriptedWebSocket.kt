package splice.dialect.responses.websocket

import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture

/** Answers each frame sent on it with the events [script] gives for that frame, on its own [listener] and before the
 *  send returns, so two live sockets never feed each other's round. */
internal open class ScriptedWebSocket(
    private val listener: WebSocket.Listener,
    private val script: (String) -> List<String>,
) : InertWebSocket() {
    override fun sendText(data: CharSequence, last: Boolean): CompletableFuture<WebSocket> {
        script(data.toString()).forEach { listener.onText(this, it, true) }
        return done()
    }
}
