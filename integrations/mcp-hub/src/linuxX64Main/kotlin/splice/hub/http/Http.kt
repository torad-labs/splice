// The HTTP the front speaks: requests from sessions on one side, short calls to the daemon on the other, and the
// newline-delimited JSON of a holder's socket. Only what MCP's streamable HTTP and the daemon's endpoints need.
package splice.hub.http

import kotlinx.serialization.json.JsonElement
import splice.hub.io.Bytes
import splice.hub.io.Clock
import splice.hub.io.IN
import splice.hub.io.Loop
import splice.hub.io.OUT
import splice.hub.io.Sys
import splice.hub.io.Watched

/** One request a session sent. Header names are lower case. */
data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
    /** Whether the client reads an answer that comes as an event stream. */
    val takesStream: Boolean get() = headers["accept"].orEmpty().split(',').any(::offersStream)

    /** Whether [range], one media range of an Accept header, names the event stream and does not refuse it with q=0. */
    private fun offersStream(range: String): Boolean {
        val parts = range.split(';').map(String::trim)
        val quality = parts.firstOrNull { it.startsWith(QUALITY, ignoreCase = true) }?.drop(QUALITY.length)
        return parts.first().equals("text/event-stream", ignoreCase = true) && (quality?.toDoubleOrNull() ?: 1.0) > 0
    }
}

/** A session's connection. One request at a time: the next is read only once this one is answered, or once it has
 *  become the session's stream, which then holds the connection until it closes. A request whose head does not pass
 *  [admits] is answered 401 and the connection closed before its body is read, so only a caller holding the bearer can
 *  make the front buffer a body. A request not whole within [REQUEST_TIMEOUT_MS] of the connection waiting for it is
 *  closed. */
class HttpConn(
    fd: Int,
    private val sys: Sys,
    private val clock: Clock,
    private val admits: (String, Map<String, String>) -> Boolean,
    private val onRequest: (HttpConn, Request) -> Unit,
) : Watched(fd) {
    val inbox = Bytes()
    private val outbox = Bytes()
    val pendingOutput: Boolean get() = outbox.size > 0

    /** The monotonic time by which the request this connection is waiting for must have arrived whole. */
    private var requestBy = clock.now() + REQUEST_TIMEOUT_MS
    var busy = false
        private set
    var streaming = false
        private set

    /** Whether the request in hand is being answered as an event stream, which [reply] ends. The connection stays
     *  [busy] all the while, so an in-place upgrade waits for it as for any other answer. */
    val answering: Boolean get() = answeredId != null

    /** The id of the request whose answer has begun as an event stream. */
    private var answeredId: JsonElement? = null

    /** The monotonic time by which the answer in hand says again that it is still coming. */
    private var keepAliveAt = 0L
    var onGone: (() -> Unit)? = null

    /** The session whose stream this is, kept for an in-place upgrade. */
    var streamOf: String? = null

    /** Set once the front is stopping: each answer says Connection: close and the connection closes after it, so a
     *  client moves to the next front rather than reusing a connection this one is about to drop. */
    var closing = false

    /** Whether everything this connection owes has been written. */
    fun quiet(): Boolean = !busy && outbox.size == 0

    /** A connection carried across an exec: [streamFor] marks a stream whose headers were already sent. */
    fun resume(saved: ByteArray, streamFor: String?) {
        inbox.append(saved)
        streamOf = streamFor
        streaming = streamFor != null
        busy = streaming
    }

    override fun events(): Int = (if (busy) 0 else IN) or (if (outbox.size > 0) OUT else 0)

    override fun deadline(): Long? = when {
        answering -> keepAliveAt
        idle -> requestBy
        else -> null
    }

    override fun due() {
        if (answering) {
            keepAliveAt = clock.now() + ANSWER_KEEPALIVE_MS
            push(": keepalive\n\n")
        } else {
            close()
        }
    }

    override fun ready(revents: Int) {
        if (revents and OUT != 0) {
            if (!sys.flush(fd, outbox)) return close()
            // the last answer of a stopping front has gone out: the connection goes with it
            if (doneStopping()) return close()
        }
        if (revents and IN != 0) {
            if (sys.readInto(fd, inbox) == 0) return close()
            parse()
        } else if (sys.gone(revents)) {
            close()
        }
    }

    override fun onClose() {
        onGone?.invoke()
    }

    private fun doneStopping(): Boolean = closing && quiet() && !streaming

    private val idle: Boolean get() = !busy && !streaming && !closed

    /** Set while [parse] runs, so a request answered at once goes back to its loop instead of nesting another. */
    private var parsing = false

    /** Answers the requests already in, one after the other, until one is still being answered or not whole yet. */
    fun parse() {
        if (parsing) return
        parsing = true
        var taken = true
        while (taken && idle) taken = takeRequest()
        parsing = false
    }

    /** Takes the next request once its head and body are in, and says whether it did; a head too large or malformed
     *  closes the connection. */
    private fun takeRequest(): Boolean {
        val end = inbox.indexOf(CRLF2)
        if (end < 0 && inbox.size <= MAX_HEADERS) return false
        if (end !in 0..MAX_HEADERS) {
            close()
            return false
        }
        val head = Head(inbox.text(0, end))
        val length = head.length()
        val start = end + CRLF2.size
        when {
            !head.valid() || length > MAX_BODY -> close()
            !admits(head.path(), head.headers) -> {
                // no bearer: 401 and close, the body unread, so it never reaches the buffer
                closing = true
                inbox.drop(inbox.size)
                reply(UNAUTHORIZED)
            }
            inbox.size >= start + length -> {
                val body = inbox.text(start, start + length)
                inbox.drop(start + length)
                busy = true
                onRequest(this, Request(head.method(), head.path(), head.headers, body))
                return true
            }
        }
        return false
    }

    /** Answers the request in hand, then reads the next. An answer already begun as a stream has sent its status, so
     *  [body] is its last event, and an empty one ends the stream with no event. */
    fun reply(status: Int, body: String = "", extra: Map<String, String> = emptyMap()) {
        if (closed) return
        val parts = if (answering) {
            lastEvent(body)
        } else {
            val bytes = body.encodeToByteArray()
            listOf(head(status, bytes.size, extra).encodeToByteArray(), bytes)
        }
        if (!queue(parts, MAX_QUEUED_HTTP_OUTPUT_BYTES)) return
        answeredId = null
        busy = false
        requestBy = clock.now() + REQUEST_TIMEOUT_MS
        when {
            !sys.flush(fd, outbox) -> close()
            closing && outbox.size == 0 -> close()
            else -> parse()
        }
    }

    /** Turns the request in hand into an event stream that holds this connection. */
    fun stream() {
        streaming = true
        openStream()
    }

    /** Begins the answer to the request in hand now, as an event stream that says every [ANSWER_KEEPALIVE_MS] it is
     *  still coming, for a client that waits only so long to hear anything. [message] adds an event and [reply] ends
     *  it. [id] is the request's own. */
    fun answerAsStream(id: JsonElement) {
        answeredId = id
        keepAliveAt = clock.now() + ANSWER_KEEPALIVE_MS
        openStream()
    }

    /** Ends an answer begun as a stream with the error [reason]. A client that has read the headers takes a connection
     *  that just closes for a call still running, and waits out its own timeout. */
    fun failAnswer(reason: String) {
        answeredId?.let { reply(OK, Rpc.error(it, reason)) }
    }

    private fun openStream() {
        outbox.append(
            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n" +
                (if (closing) CLOSE_HEADER else "") + "Transfer-Encoding: chunked\r\n\r\n",
        )
        push(": stream open\n\n")
    }

    /** One chunk on the stream: an event, or a comment that keeps it alive. A slow client is disconnected once
     *  buffering its next complete event would exceed the stream budget. */
    fun push(event: String): Boolean {
        if (closed || !queue(chunk(event), MAX_QUEUED_STREAM_OUTPUT_BYTES)) return false
        return sys.flush(fd, outbox).also { flushed -> if (!flushed) close() }
    }

    fun message(json: String): Boolean = push(messageEvent(json))

    private fun messageEvent(json: String): String = "event: message\ndata: $json\n\n"

    private fun lastEvent(json: String): List<ByteArray> {
        val last = LAST_CHUNK.encodeToByteArray()
        return if (json.isEmpty()) listOf(last) else chunk(messageEvent(json)) + last
    }

    private fun chunk(event: String): List<ByteArray> {
        val bytes = event.encodeToByteArray()
        return listOf("${bytes.size.toString(HEX)}\r\n".encodeToByteArray(), bytes, "\r\n".encodeToByteArray())
    }

    /** Queues all of [parts], or closes the connection of a client that has left too much unread for them to fit in
     *  [limit]. */
    private fun queue(parts: List<ByteArray>, limit: Long): Boolean {
        if (outbox.size.toLong() + parts.sumOf { it.size.toLong() } > limit) {
            close()
            return false
        }
        parts.forEach { outbox.append(it) }
        return true
    }

    private fun head(status: Int, size: Int, extra: Map<String, String>): String {
        val head = StringBuilder("HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n")
        if (size > 0) head.append("Content-Type: application/json\r\n")
        extra.forEach { (k, v) -> head.append("$k: $v\r\n") }
        if (closing) head.append(CLOSE_HEADER)
        head.append("Content-Length: $size\r\n\r\n")
        return head.toString()
    }
}

/** A request's head: the request line, then headers with their names lower-cased. Rejects duplicate Content-Length,
 *  unsupported Transfer-Encoding, or malformed Content-Length so the connection closes rather than guess framing. */
class Head(text: String) {
    private val lines = text.split("\r\n")
    private val parts = lines.first().split(" ")
    private val headerPairs: List<Pair<String, String>> = lines.drop(1).mapNotNull { line ->
        val colon = line.indexOf(':')
        if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
    }
    val headers: Map<String, String> = headerPairs.toMap()

    /** What Content-Length declares: 0 when absent, -1 when invalid, duplicated, or paired with Transfer-Encoding. */
    private val declared: Int = parseDeclaredLength(headerPairs)

    fun valid(): Boolean = parts.size >= 2 && declared >= 0

    fun method(): String = parts[0]

    fun path(): String = parts[1].substringBefore('?')

    fun length(): Int = declared.coerceAtLeast(0)

    private fun parseDeclaredLength(pairs: List<Pair<String, String>>): Int {
        val hasTe = pairs.any { (name, _) -> name == "transfer-encoding" }
        val lengths = pairs.filter { (name, _) -> name == "content-length" }.map { (_, value) -> value }
        return when {
            hasTe || lengths.size > 1 -> -1
            lengths.isEmpty() -> 0
            else -> lengths.single().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
                ?.toIntOrNull() ?: -1
        }
    }
}

/** A listening socket: each connection it accepts becomes an [HttpConn], up to [MAX_CONNECTIONS] at once; one more is
 *  accepted and dropped at once, so a flood of idle connections cannot grow without bound. */
class HttpListener(
    fd: Int,
    private val sys: Sys,
    private val loop: Loop,
    private val clock: Clock,
    private val admits: (String, Map<String, String>) -> Boolean,
    private val handler: (HttpConn, Request) -> Unit,
) :
    Watched(fd) {
    fun adopt(conn: Int): HttpConn = HttpConn(conn, sys, clock, admits, handler).also(loop::add)

    var accepting = true

    override fun events(): Int = if (accepting) IN else 0

    override fun ready(revents: Int) {
        while (true) {
            val conn = sys.accept(fd)
            if (conn < 0) return
            if (loop.all().count { it is HttpConn } >= MAX_CONNECTIONS) sys.release(conn) else adopt(conn)
        }
    }
}

/** One POST to the daemon's control port, answered by [done] with the status and body, or status 0 when the transport
 *  could not produce a complete answer. Connection: close, so the answer ends at end of file. */
class DaemonCall(
    private val sys: Sys,
    private val clock: Clock,
    private val path: String,
    private val key: String,
    private val body: String,
    private val done: (Int, String) -> Unit,
    fd: Int,
) : Watched(fd) {
    private val outbox = Bytes()
    private val inbox = Bytes()
    private var connected = false
    private var answered = false
    private val expiresAt = clock.now() + DAEMON_CALL_TIMEOUT_MS

    init {
        val bytes = body.encodeToByteArray()
        outbox.append(
            "POST $path HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $key\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n",
        )
        outbox.append(bytes)
        if (fd < 0) finish(0, "")
    }

    override fun events(): Int = if (!connected || outbox.size > 0) OUT else IN

    override fun deadline(): Long? = expiresAt

    override fun due() = finish(0, "")

    override fun ready(revents: Int) {
        if (!connected && revents and OUT != 0) {
            if (sys.connectFailed(fd)) return finish(0, "")
            connected = true
        }
        if (outbox.size > 0 && !sys.flush(fd, outbox)) return finish(0, "")
        if (revents and IN != 0 || sys.gone(revents)) readResponse()
    }

    private fun readResponse() {
        val read = sys.readInto(fd, inbox)
        if (exceedsResponseBounds()) return finish(0, "")
        if (read == 0) answer()
    }

    private fun exceedsResponseBounds(): Boolean {
        val end = inbox.indexOf(CRLF2)
        return (end < 0 && inbox.size > MAX_HEADERS) ||
            (end >= 0 && end > MAX_HEADERS) ||
            inbox.size > MAX_DAEMON_RESPONSE_BYTES
    }

    private fun answer() {
        val parsed = DaemonResponseParser(MAX_HEADERS, MAX_BODY).parse(inbox) ?: return finish(0, "")
        finish(parsed.status, parsed.body)
    }

    private fun finish(status: Int, text: String) {
        if (answered) return
        answered = true
        if (fd >= 0) close()
        done(status, text)
    }
}

/** Strict parser for HTTP/1.x responses returned by the daemon's control port. Dechunks raw bytes, rejects malformed
 *  or truncated chunked/length-delimited bodies, duplicate Content-Length, and unsupported Transfer-Encoding. */
internal class DaemonResponseParser(
    private val maxHeaders: Int = MAX_HEADERS,
    private val maxBody: Int = MAX_BODY,
) {
    internal data class ParsedResponse(val status: Int, val body: String)

    fun parse(inbox: Bytes): ParsedResponse? {
        val end = inbox.indexOf(CRLF2)
        if (end < 0 || end > maxHeaders) return null
        val lines = inbox.text(0, end).split("\r\n")
        val status = lines.firstOrNull()?.let(::parseStatus)
        val headers = parseHeaders(lines.drop(1))
        val body = headers?.let { parseBody(inbox, end + CRLF2.size, inbox.size, it) }
        return if (status != null && body != null) ParsedResponse(status, body) else null
    }

    private fun parseBody(inbox: Bytes, bodyStart: Int, bodyEnd: Int, headers: List<Pair<String, String>>): String? {
        val contentLength = parseContentLength(headers) ?: return null
        val chunked = parseChunked(headers) ?: return null
        return when {
            chunked && contentLength >= 0L -> null
            chunked -> dechunkBytes(inbox.data, bodyStart, bodyEnd)
            contentLength >= 0L -> fixedBody(inbox, bodyStart, bodyEnd, contentLength)
            bodyEnd - bodyStart <= maxBody -> inbox.text(bodyStart, bodyEnd)
            else -> null
        }
    }

    private fun parseStatus(statusLine: String): Int? {
        if (!statusLine.startsWith("HTTP/1.1 ") && !statusLine.startsWith("HTTP/1.0 ")) return null
        val codeText = statusLine.substring(HTTP_VERSION_PREFIX).substringBefore(' ')
        if (codeText.length != STATUS_CODE_LENGTH || codeText.any { it !in '0'..'9' }) return null
        return codeText.toIntOrNull()?.takeIf { it in MIN_HTTP_STATUS..MAX_HTTP_STATUS }
    }

    private fun parseHeaders(lines: List<String>): List<Pair<String, String>>? {
        val pairs = ArrayList<Pair<String, String>>(lines.size)
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            pairs.add(line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim())
        }
        return pairs
    }

    /** Returns -1 when absent, the declared non-negative length when valid, or null when malformed/duplicated. */
    private fun parseContentLength(pairs: List<Pair<String, String>>): Long? {
        val values = pairs.filter { (name, _) -> name == "content-length" }.map { (_, value) -> value }
        return when {
            values.isEmpty() -> -1L
            values.size > 1 -> null
            else -> values.single().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
                ?.toLongOrNull()?.takeIf { it in 0L..maxBody.toLong() }
        }
    }

    /** Returns false when absent, true when exactly chunked, or null when unsupported/malformed. */
    private fun parseChunked(pairs: List<Pair<String, String>>): Boolean? {
        val values = pairs.filter { (name, _) -> name == "transfer-encoding" }.map { (_, value) -> value }
        if (values.isEmpty()) return false
        val codings = values.flatMap { raw -> raw.split(',') }.map { it.trim().lowercase() }
        return if (codings == listOf("chunked")) true else null
    }

    private fun fixedBody(inbox: Bytes, bodyStart: Int, bodyEnd: Int, expected: Long): String? {
        if ((bodyEnd - bodyStart).toLong() != expected) return null
        return inbox.text(bodyStart, bodyEnd)
    }

    private fun dechunkBytes(data: ByteArray, bodyStart: Int, bodyEnd: Int): String? {
        val out = Bytes()
        var pos = bodyStart
        while (pos >= 0 && pos < bodyEnd) {
            val nextPos = readNextChunk(data, pos, bodyEnd, out)
            if (nextPos == CHUNK_DONE) return out.text(0, out.size)
            pos = nextPos
        }
        return null
    }

    private fun readNextChunk(data: ByteArray, pos: Int, bodyEnd: Int, out: Bytes): Int {
        val lineEnd = findCrlf(data, pos, bodyEnd) ?: return CHUNK_INVALID
        val size = parseChunkSize(data, pos, lineEnd) ?: return CHUNK_INVALID
        val next = lineEnd + 2
        return when {
            size == 0L -> if (validTrailers(data, next, bodyEnd)) CHUNK_DONE else CHUNK_INVALID
            else -> appendChunk(data, next, bodyEnd, size, out) ?: CHUNK_INVALID
        }
    }

    private fun appendChunk(data: ByteArray, next: Int, bodyEnd: Int, size: Long, out: Bytes): Int? {
        val fits = size <= bodyEnd - next - 2 && out.size.toLong() + size <= maxBody.toLong()
        val chunkLen = size.toInt()
        val endsWithCrlf = fits && data[next + chunkLen] == CR && data[next + chunkLen + 1] == LF
        return if (endsWithCrlf) {
            out.append(data, chunkLen, next)
            next + chunkLen + 2
        } else {
            null
        }
    }

    private fun parseChunkSize(data: ByteArray, start: Int, end: Int): Long? {
        if (start >= end) return null
        val line = data.decodeToString(start, end)
        val sizePart = line.substringBefore(';').trimEnd { it == ' ' || it == '\t' }
        if (sizePart.isEmpty() || sizePart.any { !isHexDigit(it) }) return null
        return sizePart.toLongOrNull(HEX)
    }

    private fun validTrailers(data: ByteArray, start: Int, bodyEnd: Int): Boolean {
        var pos = start
        while (true) {
            val lineEnd = findCrlf(data, pos, bodyEnd) ?: return false
            if (lineEnd == pos) return lineEnd + 2 == bodyEnd
            val line = data.decodeToString(pos, lineEnd)
            if (line.indexOf(':') <= 0) return false
            pos = lineEnd + 2
        }
    }

    private fun findCrlf(data: ByteArray, from: Int, limit: Int): Int? {
        var i = from
        while (i + 1 < limit) {
            if (data[i] == CR && data[i + 1] == LF) return i
            i++
        }
        return null
    }

    private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
}

/** The front's connection to one holder: whole lines each way. */
class HolderLink(
    fd: Int,
    val socket: String,
    private val sys: Sys,
    private val onLine: (String) -> Unit,
    private val onLost: () -> Unit,
) : Watched(fd) {
    val inbox = Bytes()
    private val writes = HolderWrites(sys)
    private var sealed = false
    internal var evidenceControl: HolderLink? = null
    internal var legacyReceipts: HolderLink? = null
    internal var beginRecovery: (() -> Unit)? = null
    internal var endRecovery: (() -> Unit)? = null
    internal var negotiating = false
    internal var recorded = false
    var reading = true
    val pendingOutput: Boolean get() = writes.pending

    fun hasPendingOutput(): Boolean = writes.pending

    override fun events(): Int = (if (reading) IN else 0) or (if (writes.pending) OUT else 0)

    override fun ready(revents: Int) {
        if (revents and OUT != 0 && !writes.flush(fd)) return close()
        if (!reading) {
            if (sys.gone(revents)) close()
            return
        }
        if (revents and IN != 0 || sys.gone(revents)) {
            if (sys.readInto(fd, inbox) == 0 || inbox.size > MAX_HOLDER_INPUT_BYTES) return close()
            lines()
        }
    }

    fun resumeReading() {
        if (negotiating) return
        reading = true
        lines()
    }

    /** Promotes this new front connection before it can receive the holder's retained output. */
    fun claim() {
        send("")
    }

    private fun lines() {
        var nl = inbox.indexOf(NL)
        while (nl >= 0) {
            if (closed || !reading) break
            val line = inbox.text(0, nl)
            inbox.drop(nl + 1)
            if (line.isNotBlank()) onLine(line)
            nl = inbox.indexOf(NL)
        }
    }

    /** Stops new holder writes while queued bytes drain across a replacement fence. */
    fun seal() {
        sealed = true
    }

    /** Reopens this still-live exact link after its own generation's replacement rollback. */
    fun unseal(): Boolean {
        if (closed) return false
        sealed = false
        return true
    }

    fun accepts(line: String): Boolean = !closed && !sealed && writes.accepts(line)

    fun send(line: String, delivered: HolderWritten? = null): Boolean {
        if (closed || sealed) return false
        if (!writes.append(line, delivered)) {
            close()
            return false
        }
        return writes.flush(fd).also { flushed -> if (!flushed) close() }
    }

    override fun onClose() {
        evidenceControl?.close()
        onLost()
    }
}

private val CRLF2 = "\r\n\r\n".encodeToByteArray()
private val NL = "\n".encodeToByteArray()
private const val MAX_QUEUED_HTTP_OUTPUT_BYTES = 64L * 1024 * 1024 + 64 * 1024
private const val MAX_HOLDER_INPUT_BYTES = 64 * 1024 * 1024
private const val MAX_HEADERS = 64 * 1024
private const val MAX_BODY = 64 * 1024 * 1024
private const val MAX_DAEMON_RESPONSE_BYTES = MAX_HEADERS + MAX_BODY + 4
private const val MAX_QUEUED_STREAM_OUTPUT_BYTES = 1024 * 1024L
private const val LAST_CHUNK = "0\r\n\r\n"
private const val QUALITY = "q="
private const val CLOSE_HEADER = "Connection: close\r\n"

// Well inside the 60 seconds Claude Code waits to hear anything, and as often as the daemon's own streams say it.
private const val ANSWER_KEEPALIVE_MS = 15_000L
private const val HTTP_VERSION_PREFIX = 9
private const val STATUS_CODE_LENGTH = 3
private const val MIN_HTTP_STATUS = 100
private const val MAX_HTTP_STATUS = 599
private const val CR: Byte = 13
private const val LF: Byte = 10
private const val CHUNK_INVALID = -1
private const val CHUNK_DONE = -2

// Far above what the sessions on one machine hold open (a connection per session, and one more for a stream), so it
// stops only a flood of idle connections from growing without bound.
private const val MAX_CONNECTIONS = 256

// Two minutes: far past the few seconds a client keeps an idle connection for, so a client is always the first to close
// one it is done with and never meets a connection this front closed under its next request.
private const val REQUEST_TIMEOUT_MS = 120_000L

// One bounded call leaves resolve/start budgets room to retry without treating an unanswered operation as settled.
private const val DAEMON_CALL_TIMEOUT_MS = 5_000L
private const val HEX = 16
const val OK = 200
const val ACCEPTED = 202
const val BAD_REQUEST = 400
const val UNAUTHORIZED = 401
const val NOT_FOUND = 404
const val NOT_ALLOWED = 405
const val UNAVAILABLE = 503
private val REASONS = mapOf(
    OK to "OK",
    ACCEPTED to "Accepted",
    BAD_REQUEST to "Bad Request",
    UNAUTHORIZED to "Unauthorized",
    NOT_FOUND to "Not Found",
    NOT_ALLOWED to "Method Not Allowed",
    UNAVAILABLE to "Service Unavailable",
)
