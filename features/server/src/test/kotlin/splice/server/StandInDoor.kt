// The team's door as the tests of server mode's listener stand it up: the gateway a keyed turn is routed by, in
// front of the stand-in servers a test already runs. It reads a turn, names the provider that serves it, and serves it
// by handing the body to that provider's server with what the listener said of the turn (TeamTurnMeta): the id its
// ledger row names it by, the upstream its person prefers, and none of the headers that carry a server credential. It
// is no gateway of its own: which provider a model picks, a model's window and a kept-alive answer are the gateway's,
// proven where the gateway is.
package splice.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import splice.core.pool.PREFERRED_UPSTREAM_HEADER
import splice.core.server.SharedHead
import splice.core.turn.SERVED_TURN_HEADER
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.relay.ProviderFilter
import splice.server.relay.RoutedTeamTurn
import splice.server.relay.TeamAccess
import splice.server.relay.TeamGateway
import splice.server.relay.TeamTurnMeta
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** Headers a client's connection owns, which never ride on to a provider's server. */
private val connectionHeaders = setOf("host", "content-length", "connection", "transfer-encoding", "upgrade", "expect")

/** Headers of a provider's answer that describe its own connection and are not the client's to read. */
private val answerHeaders = setOf("content-length", "transfer-encoding", "connection", "content-type", ":status")

internal class StandInDoor(private val providers: List<SharedHead>) : TeamGateway {
    private val http = HttpClient.newHttpClient()

    override suspend fun routed(
        call: ApplicationCall,
        voice: RefusalVoice,
        counting: Boolean,
        access: TeamAccess,
    ): RoutedTeamTurn? {
        val body = call.receiveText()
        val request = JsonScalars.objectOrNull(Json, body)
        if (request == null) {
            voice.refuse(call, HttpStatus.BAD_REQUEST, "the request body is not a JSON object")
            return null
        }
        // A model names its provider before `--`, as a gateway's selector does; one provider serves every model.
        val named = JsonScalars.str(request, "model").orEmpty().substringBefore("--")
        val served = providers.filter { access.serves(it.key, setOf(it.key, it.command)) }
        val provider = served.firstOrNull { it.command == named || it.key == named } ?: served.firstOrNull()
        if (provider == null) {
            voice.refuse(call, HttpStatus.NOT_FOUND, "no provider this server serves runs that model")
            return null
        }
        val path = if (counting) "/v1/messages/count_tokens" else "/v1/messages"
        return Routed(call, provider, path, body)
    }

    override suspend fun models(call: ApplicationCall, voice: RefusalVoice, serves: ProviderFilter) {
        call.respondText("""{"data":[]}""", ContentType.Application.Json)
    }

    private inner class Routed(
        private val call: ApplicationCall,
        private val served: SharedHead,
        private val path: String,
        private val body: String,
    ) : RoutedTeamTurn {
        override val provider: String = served.key
        override val names: Set<String> = setOf(served.key, served.command)

        override suspend fun serve(meta: TeamTurnMeta) {
            val notice = meta.notice
            if (notice != null) return call.respondText(notice, ContentType.Application.Json)
            val asked = asked(meta)
            val answer = withContext(Dispatchers.IO) { http.send(asked, HttpResponse.BodyHandlers.ofInputStream()) }
            answered(answer)
        }

        /** The turn as the provider's server is handed it: the caller's headers less its connection's and the
         *  withheld ones, and what the listener said of the turn. */
        private fun asked(meta: TeamTurnMeta): HttpRequest {
            val asked = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${served.port}$path"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
            val kept = call.request.headers.names()
                .filter { it.lowercase() !in connectionHeaders && it.lowercase() !in meta.withheldHeaders }
            kept.forEach { name -> call.request.headers.getAll(name).orEmpty().forEach { asked.header(name, it) } }
            meta.servedTurn?.let { asked.setHeader(SERVED_TURN_HEADER, it) }
            meta.preferredUpstream?.let { asked.setHeader(PREFERRED_UPSTREAM_HEADER, it) }
            return asked.build()
        }

        /** The provider's [answer] written to the client as it arrives. */
        private suspend fun answered(answer: HttpResponse<InputStream>) {
            val headers = answer.headers().map().filterKeys { it.lowercase() !in answerHeaders }
            headers.forEach { (name, values) -> values.forEach { call.response.header(name, it) } }
            val type = answer.headers().firstValue("content-type").map(ContentType::parse).orElse(null)
            call.respondOutputStream(type, HttpStatusCode.fromValue(answer.statusCode())) {
                answer.body().use { stream ->
                    val chunk = ByteArray(CHUNK_BYTES)
                    var read = stream.read(chunk)
                    while (read >= 0) {
                        write(chunk, 0, read)
                        flush()
                        read = stream.read(chunk)
                    }
                }
            }
        }
    }
}

private const val CHUNK_BYTES = 8_192
