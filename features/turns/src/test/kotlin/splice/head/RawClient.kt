// What the tests of a client that hangs up share: the raw socket it asks on, the compaction it asks for, and the wait
// for a state that changes on the server with no signal to await.
package splice.head

import kotlinx.coroutines.delay
import java.net.Socket

/** A streamed compaction parked upstream: Claude Code's verbatim summarizer marker makes it a compaction
 *  (CompactClassifier), and SCENARIO:hold parks the upstream after its first delta ("held") until the test
 *  releases it. */
internal const val HELD_COMPACTION: String = """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
    """"system":"SCENARIO:hold You are tasked with summarizing conversations for another agent.",""" +
    """"messages":[{"role":"user","content":"compact"}]}"""

/** Sends [json] as [session]'s turn and returns the open socket. The caller's close() is a real FIN: no HTTP-client
 *  pool or cancellation semantics stand between it and the head. */
internal fun openTurn(port: Int, session: String, json: String): Socket {
    val socket = Socket("127.0.0.1", port)
    val request = "POST /v1/messages HTTP/1.1\r\n" +
        "Host: 127.0.0.1:$port\r\n" +
        "Authorization: Bearer test-inference-token\r\n" +
        "Content-Type: application/json\r\n" +
        "x-claude-code-session-id: $session\r\n" +
        "Content-Length: ${json.toByteArray().size}\r\n" +
        "Connection: close\r\n\r\n" + json
    socket.getOutputStream().write(request.toByteArray())
    socket.getOutputStream().flush()
    return socket
}

/** Whether [cond] came true within [capMs], asked every [everyMs] and once more at the end: for gate, mock and file state
 *  that changes server-side with no signal to await. */
internal suspend fun pollUntil(capMs: Long, everyMs: Long = 50L, cond: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + capMs
    while (System.currentTimeMillis() < deadline) {
        if (cond()) return true
        delay(everyMs)
    }
    return cond()
}
