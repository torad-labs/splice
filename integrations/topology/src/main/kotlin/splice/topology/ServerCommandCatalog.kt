package splice.topology

import splice.core.topology.AuthKindRegistry
import splice.core.topology.DialectWires
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding

/** A command has the same owner and eligibility at boot, on configure and in the server status picker. */
public class ServerCommandCatalog(private val topology: Topology) {
    public data class Candidate(
        val name: String,
        val provider: String,
        val dialect: String,
        val kind: String,
        val authKind: String,
        val reason: String?,
    )

    private val commands = topology.heads.map { (key, head) -> head.claude.command ?: key }
    private val offered = (commands + topology.providers.keys).distinct()
    private val names = offered.joinToString(", ").ifEmpty { "none" }

    internal fun findings(): List<TopologyFinding> {
        val asked = topology.server.commands
        val empty = "list at least one command to serve; the commands here are $names".takeIf { asked.isEmpty() }
        val refused = asked.mapNotNull { resolve(it).refusal?.finding }
        return (listOfNotNull(empty) + refused).map { TopologyFinding("$SERVER_TABLE.commands", it) }
    }

    public fun candidates(): List<Candidate> = offered.mapNotNull { name ->
        val resolved = resolve(name)
        // A provider shadowed by a head key is not another selectable command.
        if (resolved.head && name !in commands) return@mapNotNull null
        val provider = topology.providers[resolved.provider]
        Candidate(
            name,
            resolved.provider,
            provider?.let { DialectWires.name(it.dialect) } ?: UNKNOWN_VALUE,
            if (resolved.head) "head" else "provider",
            provider?.auth?.kind ?: UNKNOWN_VALUE,
            resolved.refusal?.reason,
        )
    }

    private data class Resolution(val provider: String, val head: Boolean, val refusal: Refusal?)

    /** Findings name the bad TOML command; the picker already shows the name and needs the remedy. */
    private data class Refusal(val finding: String?, val reason: String)

    private fun resolve(name: String): Resolution {
        val keys = topology.resolveHeadKeys(name)
        val head = keys.firstOrNull()
        val key = head?.let { topology.heads.getValue(it).provider } ?: name
        val provider = topology.providers[key]
        return Resolution(key, head != null, refusal(name, keys, key, provider))
    }

    private fun refusal(name: String, keys: List<String>, key: String, provider: ProviderConfig?): Refusal? {
        val head = keys.firstOrNull()
        return when {
            name == SERVER_TABLE -> Refusal(
                "no served command may be named '$SERVER_TABLE': that path on the listener is the server's own API",
                "'$SERVER_TABLE' is reserved for team server mode's own API routes.",
            )
            head == null && provider == null -> absent(name)
            keys.size > 1 -> Refusal(
                "'$name' names more than one head (${keys.joinToString(", ")}); name one",
                "Command '$name' is shared by more than one head.",
            )
            name in topology.providers && name != key -> Refusal(
                "'$name' is the command of head $head, which runs $key, and also the key of " +
                    "another provider; rename one so that the name means one provider",
                "Command '$name' collides with provider '$name'; rename one so each name means one provider.",
            )
            // An undeclared provider already has its own finding on the head.
            provider == null -> Refusal(null, "Provider '$key' is not declared under [providers].")
            else -> personalPlan(name, provider)
        }
    }

    /** What is off has its own finding; the command is served again once that is fixed. */
    private fun absent(name: String): Refusal = topology.offReason(name)
        ?.let { Refusal(null, "'$name' is off: $it") }
        ?: Refusal(
            "'$name' is no command a head or provider here runs; the commands here are $names",
            "Unknown command '$name'.",
        )

    private fun personalPlan(name: String, provider: ProviderConfig): Refusal? {
        val kind = provider.auth.kind
        val registered = AuthKindRegistry.from(kind)
        if (registered == null && !AuthKindRegistry.isOAuth(kind)) return null
        val login = registered?.signInLabel ?: kind
        return Refusal(
            "'$name' signs with a personal plan login ($login), and such a plan's terms are for one person, so " +
                "it is not served to a team's keys; serve a command on an API-key or self-hosted provider",
            "Uses a personal plan login ($login), which is licensed for one person and cannot be served to a " +
                "team. Add an API-key or self-hosted provider to serve a team.",
        )
    }
}

private const val UNKNOWN_VALUE = "unknown"
