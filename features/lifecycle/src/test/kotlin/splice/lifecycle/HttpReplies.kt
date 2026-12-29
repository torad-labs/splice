package splice.lifecycle

import com.sun.net.httpserver.HttpExchange

/** A stand-in daemon's answer: 200 with [body] as JSON. */
internal fun HttpExchange.reply(body: String) {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
