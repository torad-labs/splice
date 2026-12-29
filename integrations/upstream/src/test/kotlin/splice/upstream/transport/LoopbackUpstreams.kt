// What the suites that answer posts from a plain socket of their own share: how a request's head is read off the
// connection, and the post that dials the server. Each keeps its own server, whose answers are its subject.
package splice.upstream.transport

import splice.upstream.RetryNotice
import splice.upstream.failure.Replies
import java.io.InputStream
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

/** Reads one request's head from [input] and answers the body length it states, 0 when it states none, or null once
 *  the client has closed the connection. */
internal fun requestBodyLength(input: InputStream): Int? {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
        val next = input.read()
        if (next == -1) return null
        head.append(next.toChar())
    }
    val header = head.lineSequence().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
    return header?.substringAfter(':')?.trim()?.toInt() ?: 0
}

/** A post to the test's own server on [port], each retry told to [retries]. */
internal fun loopbackContext(port: Int, retries: MutableList<String>) = PostContext(
    url = "http://127.0.0.1:$port/v1/messages",
    auth = fakeAuth,
    extraHeaders = { emptyMap() },
    replies = Replies(OpenAiReplies),
    observers = PostObservers(onRetry = RetryNotice { retries += it }),
)
