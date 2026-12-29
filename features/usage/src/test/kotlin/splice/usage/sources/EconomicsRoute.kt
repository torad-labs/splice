// Drives GET /api/economics for one head the way the console does, so tests read the real payload.
package splice.usage.sources

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import splice.usage.UsageHeads
import splice.usage.economics.EconomicsPayloads
import splice.usage.economics.HeadEconomicsSource

/** The hours one read shows, by the hour each starts at, and the hours it names as not read. */
internal data class EconomicsAnswer(val hours: Map<Long, JsonObject>, val notRead: List<Long>)

internal class EconomicsRoute(source: HeadEconomicsSource) {
    private val payloads = EconomicsPayloads(UsageHeads { listOf(head("synthetic", source)) })

    fun read(): EconomicsAnswer {
        var body = ""
        testApplication {
            application {
                routing {
                    get("/api/economics") { call.respondText(payloads.economicsJson(), ContentType.Application.Json) }
                }
            }
            body = client.get("/api/economics").bodyAsText()
        }
        val head = Json.parseToJsonElement(body).jsonObject.getValue("heads").jsonArray.single().jsonObject
        return EconomicsAnswer(
            head.getValue("buckets").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("hour").jsonPrimitive.long },
            head["not_read_hours"]?.jsonArray.orEmpty().map { it.jsonPrimitive.long },
        )
    }
}
