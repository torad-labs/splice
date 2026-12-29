// NEW: the parts of a JDK websocket no transport test is about, so each test's socket says only what it does.
package splice.dialect.responses.websocket

import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture

/** An open socket that accepts every send at once and never answers. */
open class InertWebSocket : WebSocket {
    override fun sendText(data: CharSequence, last: Boolean): CompletableFuture<WebSocket> = done()

    override fun sendBinary(data: ByteBuffer, last: Boolean): CompletableFuture<WebSocket> = done()

    override fun sendPing(message: ByteBuffer): CompletableFuture<WebSocket> = done()

    override fun sendPong(message: ByteBuffer): CompletableFuture<WebSocket> = done()

    override fun sendClose(statusCode: Int, reason: String): CompletableFuture<WebSocket> = done()

    override fun request(n: Long) = Unit

    override fun getSubprotocol(): String = ""

    override fun isOutputClosed(): Boolean = false

    override fun isInputClosed(): Boolean = false

    override fun abort() = Unit

    protected fun done(): CompletableFuture<WebSocket> = CompletableFuture.completedFuture(this)
}
