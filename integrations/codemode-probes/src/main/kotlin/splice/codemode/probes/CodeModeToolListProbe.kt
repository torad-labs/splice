package splice.codemode.probes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.catalog.CodeModePresentation
import splice.codemode.bridge.surface.CodeModeToolSurface

/** The tool list a request carries when the client has no tools: the production surface over an empty conversation. */
public class CodeModeToolListProbe {
    public fun evaluate(request: JsonObject): JsonObject {
        val policy = CodeModeToolPolicy(
            presentation = CodeModePresentation(modelMessages = request["model_messages"] as? JsonObject),
        )
        val empty = buildJsonObject { put("input", JsonArray(emptyList())) }
        val sent = CodeModeToolSurface {}.injectTool(empty, emptySet(), policy)
        val item = sent.getValue("input").jsonArray.first().jsonObject
        return buildJsonObject { put("tools", item.getValue("tools")) }
    }
}
