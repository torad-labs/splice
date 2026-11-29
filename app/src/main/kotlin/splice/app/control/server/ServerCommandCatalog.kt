// Classifies every head command and provider in splice.toml into team-servable (eligible) vs personal-plan or
// colliding (ineligible) entries for GET /api/server/status, mirroring ServerChecks' exact eligibility rules.
package splice.app.control.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.topology.AuthKindRegistry
import splice.core.topology.DialectWires
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

internal data class CommandCandidate(
    val name: String,
    val provider: String,
    val dialect: String,
    val kind: String,
    val authKind: String,
    val reason: String? = null,
)

internal data class ServerCommandCatalog(
    val eligible: List<CommandCandidate>,
    val ineligible: List<CommandCandidate>,
) {
    fun eligibleJson(): JsonArray = buildJsonArray {
        eligible.forEach { entry ->
            add(
                buildJsonObject {
                    put("name", entry.name)
                    put("provider", entry.provider)
                    put("dialect", entry.dialect)
                    put("kind", entry.kind)
                    put("auth_kind", entry.authKind)
                },
            )
        }
    }

    fun ineligibleJson(): JsonArray = buildJsonArray {
        ineligible.forEach { entry ->
            add(
                buildJsonObject {
                    put("name", entry.name)
                    put("provider", entry.provider)
                    put("dialect", entry.dialect)
                    put("kind", entry.kind)
                    put("auth_kind", entry.authKind)
                    put("reason", entry.reason)
                },
            )
        }
    }
}

internal object ServerCommandClassifier {
    fun classify(topology: Topology): ServerCommandCatalog {
        val eligible = mutableListOf<CommandCandidate>()
        val ineligible = mutableListOf<CommandCandidate>()
        val seen = mutableSetOf<String>()

        topology.heads.forEach { (headKey, head) ->
            val command = head.claude.command ?: headKey
            if (seen.add(command)) {
                val entry = classifyHead(topology, command, head)
                if (entry.reason == null) eligible += entry else ineligible += entry
            }
        }
        topology.providers.forEach { (providerKey, provider) ->
            if (topology.resolveHeadKeys(providerKey).isEmpty() && seen.add(providerKey)) {
                val entry = classifyProvider(providerKey, provider)
                if (entry.reason == null) eligible += entry else ineligible += entry
            }
        }
        return ServerCommandCatalog(eligible, ineligible)
    }

    private fun classifyHead(topology: Topology, command: String, head: HeadConfig): CommandCandidate {
        val provider = topology.providers[head.provider]
        val dialect = provider?.let { DialectWires.name(it.dialect) } ?: UNKNOWN_VALUE
        val authKind = provider?.auth?.kind ?: UNKNOWN_VALUE
        val reason = headRefusal(topology, command, head, provider)
        return CommandCandidate(command, head.provider, dialect, KIND_HEAD, authKind, reason)
    }

    private fun classifyProvider(providerKey: String, provider: ProviderConfig): CommandCandidate {
        val dialect = DialectWires.name(provider.dialect)
        val reason = if (providerKey == RESERVED_SERVER_NAME) {
            RESERVED_REASON
        } else {
            personalPlanReason(provider)
        }
        return CommandCandidate(providerKey, providerKey, dialect, KIND_PROVIDER, provider.auth.kind, reason)
    }

    private fun headRefusal(
        topology: Topology,
        command: String,
        head: HeadConfig,
        provider: ProviderConfig?,
    ): String? = when {
        command == RESERVED_SERVER_NAME -> RESERVED_REASON
        provider == null -> "Provider '${head.provider}' is not declared under [providers]."
        topology.resolveHeadKeys(command).size > 1 -> "Command '$command' is shared by more than one head."
        command in topology.providers && command != head.provider ->
            "Command '$command' collides with provider '$command'; rename one so each name means one provider."
        else -> personalPlanReason(provider)
    }

    private fun personalPlanReason(provider: ProviderConfig): String? {
        val kind = provider.auth.kind
        val registered = AuthKindRegistry.from(kind)
        if (registered == null && !AuthKindRegistry.isOAuth(kind)) return null
        val label = registered?.signInLabel ?: kind
        return "Uses a personal plan login ($label), which is licensed for one person and cannot be served to a " +
            "team. Add an API-key or self-hosted provider to serve a team."
    }
}

private const val KIND_HEAD = "head"
private const val KIND_PROVIDER = "provider"
private const val UNKNOWN_VALUE = "unknown"
private const val RESERVED_SERVER_NAME = "server"
private const val RESERVED_REASON = "'server' is reserved for team server mode's own API routes."
