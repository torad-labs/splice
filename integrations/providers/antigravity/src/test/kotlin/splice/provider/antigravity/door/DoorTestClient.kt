package splice.provider.antigravity.door

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets

internal fun invocation(client: HttpClient, bridge: DoorToolBridge, part: Int = 0): JsonObject {
    val spec = bridge.acpServerSpec()
    val url = spec.getValue("url").jsonPrimitive.content.substringBeforeLast('/') + "/" + DOOR_HOOK_SERVER
    val auth = spec.getValue("headers").jsonArray.first().jsonObject.getValue("value").jsonPrimitive.content
    fun post(query: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("$url?$query")).header("Authorization", auth)
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }
    val response = post(bridge.systemHook.query(part))
    assertEquals(200, response.statusCode())
    assertEquals(200, post(bridge.systemHook.query(part, ack = true)).statusCode())
    return Json.parseToJsonElement(response.body()).jsonObject
}

internal fun postToolCall(client: HttpClient, bridge: DoorToolBridge, name: String, symbol: String): String =
    postToolCall(client, bridge, name, buildJsonObject { put("symbol", symbol) })

internal fun postToolCall(client: HttpClient, bridge: DoorToolBridge, name: String, arguments: JsonObject): String {
    val spec = bridge.acpServerSpec()
    val url = spec.getValue("url").jsonPrimitive.content
    val auth = spec.getValue("headers").jsonArray.first().jsonObject.getValue("value").jsonPrimitive.content
    val body = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "tools/call")
        putJsonObject("params") {
            put("name", name)
            put("arguments", arguments)
        }
    }
    val req = HttpRequest.newBuilder(URI.create(url))
        .header("Authorization", auth)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
        .build()
    return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body()
}
