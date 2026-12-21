package splice.mcp.harness

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

private const val CODEX_CONFIG_READ_REASON = "Could not read the Codex user configuration layer."
private const val CODEX_CONFIG_LAYER_REASON = "The Codex user configuration layer for this home was not found."

/** Resolves the unprofiled user layer and its optimistic version through Codex's own config API. */
internal class NativeCodexMcpLayers {
    public suspend fun read(session: NativeCodexMcpRpcSession, configFile: Path, target: Path): NativeCodexMcpLayer {
        val response = try {
            session.request("config/read", buildJsonObject { put("includeLayers", true) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeCodexMcpRpcFailure) {
            fail(CODEX_CONFIG_READ_REASON, failure)
        } catch (failure: IOException) {
            fail(CODEX_CONFIG_READ_REASON, failure)
        }
        val root = response as? JsonObject ?: fail(CODEX_CONFIG_READ_REASON)
        val layers = root["layers"] as? JsonArray
        return layers?.firstNotNullOfOrNull { element -> parse(element, configFile, target) }
            ?: fail(CODEX_CONFIG_LAYER_REASON)
    }

    private fun parse(element: JsonElement, configFile: Path, target: Path): NativeCodexMcpLayer? {
        val layer = element as? JsonObject
        val source = layer?.get("name") as? JsonObject
        val sourceType = JsonScalars.str(source, "type")
        val profile = JsonScalars.str(source, "profile")
        val layerPath = pathOrNull(JsonScalars.str(source, "file"))
        val config = layer?.get("config") as? JsonObject
        val version = JsonScalars.str(layer, "version")
        return when {
            sourceType != "user" -> null
            profile != null -> null
            layerPath == null -> null
            layerPath != configFile && layerPath != target -> null
            config == null -> null
            version == null -> null
            else -> NativeCodexMcpLayer(config, version)
        }
    }

    private fun fail(reason: String, cause: Throwable? = null): Nothing =
        throw NativeCodexMcpConfigFailure(reason, cause)

    private fun pathOrNull(file: String?): Path? =
        try {
            file?.let { Path.of(it).toAbsolutePath().normalize() }
        } catch (failure: InvalidPathException) {
            HandledFailures.record("native_codex_mcp_layers.parse_path", failure)
            null
        }
}

internal data class NativeCodexMcpLayer(public val config: JsonObject, public val version: String)
