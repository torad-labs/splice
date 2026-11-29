// Control-plane client for fetching live provider/account availability with graceful fallback to /api/accounts.
package splice.app.cli.accounts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityContext
import splice.accounts.availability.AvailabilityReport
import splice.app.cli.AdminSupport
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.MgmtKeyRead
import java.net.HttpURLConnection

/** Best-effort live availability read; returns null when the daemon is unreachable or gives no valid payload. */
internal interface AvailabilitySource {
    fun read(): AvailabilityReport?
}

/** No-op availability source for offline paths and tests that do not exercise live daemon queries. */
internal object NoAvailability : AvailabilitySource {
    override fun read(): AvailabilityReport? = null
}

/** Minimal HTTP GET seam so fallback behavior can be verified without binding a live daemon. */
internal interface AvailabilityTransport {
    fun get(path: String): ControlReply?
}

/** Loopback control-plane GET transport authenticated with the local management key. */
internal class ControlPlaneAvailabilityTransport(private val env: EnvReader) : AvailabilityTransport {
    override fun get(path: String): ControlReply? {
        val key = (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key ?: return null
        val url = "http://127.0.0.1:${AdminSupport.controlPort(env)}$path"
        return ControlPlaneClient.send(url, "GET", key, readTimeoutMs = AVAILABILITY_READ_TIMEOUT_MS)
    }
}

/** Reads `GET /api/accounts/availability`, falling back to `GET /api/accounts` when talking to an older daemon. */
internal class DaemonAvailabilitySource(
    private val env: EnvReader = EnvReader(System::getenv),
    private val transport: AvailabilityTransport = ControlPlaneAvailabilityTransport(env),
    private val calculator: AccountAvailability = AccountAvailability(),
) : AvailabilitySource {

    override fun read(): AvailabilityReport? {
        val reply = transport.get(AVAILABILITY_PATH) ?: return null
        return when {
            reply.status in ControlPlaneClient.OK_RANGE -> AccountAvailabilityJson.decode(reply.body)
            reply.status == HttpURLConnection.HTTP_NOT_FOUND -> fallbackFromAccounts()
            else -> null
        }
    }

    private fun fallbackFromAccounts(): AvailabilityReport? {
        val accountsReply = transport.get(ACCOUNTS_PATH)
            ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
            ?: return null
        val context = readFallbackModelsContext()
        return calculator.fromAccountsJson(accountsReply.body, context)
    }

    private fun readFallbackModelsContext(): AvailabilityContext {
        val modelsReply = transport.get(MODELS_PATH)
            ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
            ?: return AvailabilityContext()
        val root = JsonScalars.objectOrNull(Json, modelsReply.body) ?: return AvailabilityContext()
        val heads = (root["heads"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val providersByHead = LinkedHashMap<String, String>()
        val modelsByHead = LinkedHashMap<String, List<String>>()
        heads.forEach { headObj ->
            val headKey = JsonScalars.str(headObj, "head")?.takeIf(String::isNotBlank) ?: return@forEach
            JsonScalars.str(headObj, "provider")?.takeIf(String::isNotBlank)?.let { providersByHead[headKey] = it }
            val ids = (headObj["models"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .mapNotNull { modelObj -> JsonScalars.str(modelObj, "id")?.takeIf(String::isNotBlank) }
                .distinct()
            if (ids.isNotEmpty()) modelsByHead[headKey] = ids
        }
        val doorModels = extractCatalogModels(root)
        return AvailabilityContext(
            modelsByHead = modelsByHead,
            providersByHead = providersByHead,
            doorProviders = doorModels,
        )
    }

    private fun extractCatalogModels(root: JsonObject): Map<String, List<String>> {
        val models = (root["models"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        if (models.isEmpty()) return emptyMap()
        val byProvider = LinkedHashMap<String, MutableList<String>>()
        models.forEach { entry ->
            val provider = JsonScalars.str(entry, "provider")?.takeIf(String::isNotBlank) ?: return@forEach
            val id = JsonScalars.str(entry, "id")?.takeIf(String::isNotBlank) ?: return@forEach
            byProvider.getOrPut(provider) { mutableListOf() }.add(id)
        }
        return byProvider.mapValues { (_, list) -> list.distinct() }
    }
}

internal const val AVAILABILITY_PATH: String = "/api/accounts/availability"
internal const val ACCOUNTS_PATH: String = "/api/accounts"
internal const val MODELS_PATH: String = "/api/models"

// why: 1.5s read timeout keeps CLI listings and pre-launch checks snappy while giving a busy daemon room to reply.
private const val AVAILABILITY_READ_TIMEOUT_MS = 1_500
