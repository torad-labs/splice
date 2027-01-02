// A model server that says which weights answered, as a test scripts it. It answers the way vLLM with the training
// platform's sampler plugin does: the stamp on the top level of a JSON answer, or in a stream's first event.
package splice.app.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One call as the server got it: each line of the digest header, and the body. */
internal data class StampAsked(val pins: List<String>, val body: String)

internal class StampServer(val name: String, val port: Int, digest: String) {
    val asked = CopyOnWriteArrayList<StampAsked>()

    /** The stamp as JSON; null answers without one. */
    @Volatile var stamp: String? = stampOf(digest, name)

    /** The pieces a stream is written in; null writes the ordinary stream. */
    @Volatile var pieces: List<String>? = null

    /** What the stream waits for before its second piece. */
    @Volatile var gate: CountDownLatch? = null

    /** A refusal in place of any answer: its status and body. */
    @Volatile var refuses: Pair<Int, String>? = null

    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
        executor = workers
        createContext("/health") { it.use { call -> call.sendResponseHeaders(200, -1) } }
        createContext("/v1/models") { it.use { call -> whole(call, 200, MODELS) } }
        createContext("/v1/chat/completions") { it.use(::answer) }
        start()
    }

    fun reset(digest: String) {
        stamp = stampOf(digest, name)
        pieces = null
        gate = null
        refuses = null
        asked.clear()
    }

    fun stop() {
        gate?.countDown()
        server.stop(0)
        workers.shutdownNow()
    }

    private fun answer(call: HttpExchange) {
        val body = call.requestBody.use { String(it.readBytes()) }
        asked += StampAsked(call.requestHeaders[PIN_HEADER].orEmpty().toList(), body)
        // Headers are no evidence, whatever they say.
        call.responseHeaders.add(SERVED_HEADER, echoedDigest)
        val refused = refuses
        when {
            refused != null -> whole(call, refused.first, refused.second)
            "\"stream\":true" in body -> stream(call)
            else -> whole(call, 200, """{${field()}"model":"$SHARED_ALIAS","choices":[$SAID],$USAGE}""")
        }
    }

    private fun stream(call: HttpExchange) {
        call.responseHeaders.add("Content-Type", "text/event-stream")
        call.sendResponseHeaders(200, 0)
        (pieces ?: listOf(first(), WORD_PIECE, END_PIECE)).forEachIndexed { at, piece ->
            if (at == 1) gate?.await(GATE_SECONDS, TimeUnit.SECONDS)
            call.responseBody.write(piece.toByteArray())
            call.responseBody.flush()
        }
    }

    private fun field(): String = stamp?.let { "\"stamp\":$it," }.orEmpty()

    /** The ordinary stream's first event. */
    fun first(): String =
        """data: {${field()}"model":"$SHARED_ALIAS","choices":[{"index":0,"delta":{"role":"assistant"}}]}""" +
            "\n\n"

    private fun whole(call: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray()
        call.responseHeaders.add("Content-Type", "application/json")
        call.sendResponseHeaders(status, bytes.size.toLong())
        call.responseBody.write(bytes)
    }
}

internal fun stampOf(digest: String, instance: String, execution: String = "rehearsal"): String =
    """{"execution":"$execution","model":"$digest","instance":"$instance","generation":3,""" +
        """"weakest_basis":"load","attestation":"${"c".repeat(64)}"}"""

internal const val PIN_HEADER = "X-Torad-Requested-Model-SHA256"
internal const val SERVED_HEADER = "X-Torad-Served-Model-SHA256"
internal const val SHARED_ALIAS = "team-model"
internal const val SECRET_WORD = "invented-words"
internal val echoedDigest = "d".repeat(64)
internal const val WORD_PIECE =
    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$SECRET_WORD\"}}]}\n\n"
internal const val END_PIECE =
    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
private const val SAID =
    "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"$SECRET_WORD\"},\"finish_reason\":\"stop\"}"
private const val USAGE = "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}"
private const val MODELS = """{"object":"list","data":[{"id":"$SHARED_ALIAS","object":"model"}]}"""
private const val GATE_SECONDS = 20L
