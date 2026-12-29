// NEW: custom-provider (issue #680, cp-schema) — the `[door]` table of splice.toml. Today it holds the door's named
// commands: a team's wrapper starts Claude Code on the door through one, on its own head's model and picker, without
// moving the person's plain `claude` lane (cp-command). The words are read as strings and checked by [DoorChecks], so a
// bad value is one finding among all of them, never a decode error that hides the rest.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.topology.gateway.GatewaySelectorPrefixes
import splice.core.topology.toml.TomlKeys

@Serializable
public data class DoorConfig(
    /** `[door.commands.<name>]`: the commands a wrapper starts Claude Code on the door through, by name. */
    val commands: Map<String, DoorCommandConfig> = emptyMap(),
    /** `[door.selector_aliases]`: an old selector prefix (`claude-ollama--`) read as the provider it stood for
     *  (`ollama`), so a selector a caller holds under a head's custom `discovery_prefix` keeps working once that head
     *  is gone. The gateway's own legacy prefixes need no entry. */
    @SerialName("selector_aliases") private val selectorAliases: Map<String, String> = emptyMap(),
) {
    /** Prefixes without the key quotes the TOML decoder preserves. */
    public val selectorPrefixes: Map<String, String>
        get() {
            val keys = TomlKeys()
            return selectorAliases.mapKeys { (prefix, _) -> keys.unquote(prefix) }
        }
}

/** One `[door.commands.<name>]`: the provider whose pinned model a session of the command starts on. An older file names
 *  a `head` in place of the `provider`, or says "head" or "door" in [models], which chose between two /model lists
 *  that are one now: the word is still checked, and changes nothing. */
@Serializable
public data class DoorCommandConfig(
    val head: String = "",
    val provider: String = "",
    val models: String? = null,
) {
    /** The key of the provider this command runs on: `provider`, or the provider of the head an older file names in
     *  `head`, which is read and never rewritten. Null when it names neither. */
    public fun providerKey(heads: Map<String, HeadConfig>): String? =
        provider.ifBlank { heads[head]?.provider.orEmpty() }.ifBlank { null }
}

/** The [DoorCommandConfig.models] word for the head's own rows, the default. */
internal const val DOOR_MODELS_HEAD: String = "head"

/** The [DoorCommandConfig.models] word for the door's whole picker. */
internal const val DOOR_MODELS_DOOR: String = "door"

/** Why a `[door.commands.*]` table cannot run: its provider, its word, its name. Each finding names its dotted path. */
public class DoorChecks(private val topology: Topology) {
    public fun findings(): List<TopologyFinding> = commandFindings() + aliasFindings()

    private fun commandFindings(): List<TopologyFinding> = topology.door.commands.flatMap { (name, command) ->
        listOfNotNull(target(name, command), models(name, command), name(name))
    }

    /** An alias is a prefix a selector begins with, which ends where the model id starts (`--`), for a provider
     *  splice.toml declares: the `claude-ollama--` a head gave, or any other old nonempty prefix (`zeta--`). It may not
     *  be another provider's own `claude-<provider>--`, which that provider's models are listed under. */
    private fun aliasFindings(): List<TopologyFinding> = topology.door.selectorPrefixes.mapNotNull { (prefix, to) ->
        val why = when {
            !prefix.endsWith(ALIAS_END) || prefix == ALIAS_END ->
                "must end with \"$ALIAS_END\", where the model id starts, after something: claude-ollama-- or zeta--"
            !topology.declaresProvider(to) -> "names provider \"$to\", which splice.toml does not declare"
            topology.providers.keys.any { it != to && prefix == GatewaySelectorPrefixes.canonical(it) } ->
                "is the prefix of another provider's own models, so it cannot name \"$to\""
            else -> null
        }
        why?.let { TopologyFinding("door.selector_aliases.\"$prefix\"", it) }
    }

    /** The provider a command runs on, by `provider` or, in an older file, by the `head` it names. */
    private fun target(name: String, command: DoorCommandConfig): TopologyFinding? {
        val named = command.provider.isNotBlank()
        val path = "door.commands.$name." + if (named) "provider" else "head"
        val why = (if (named) providerProblem(command.provider) else headProblem(command))
            ?: claudeProblem(command.providerKey(topology.heads))
        return why?.let { TopologyFinding(path, it) }
    }

    private fun providerProblem(provider: String): String? =
        "names a provider splice.toml does not declare; name one of its [providers.*] tables"
            .takeIf { !topology.declaresProvider(provider) }

    /** A command an older file gives a head has no provider while that head is off, so it goes off with it. */
    private fun headProblem(command: DoorCommandConfig): String? {
        val off = topology.switchedOff("heads.${command.head}")
        return when {
            command.head.isBlank() -> "names no provider; set provider to the key of a [providers.*] table"
            off != null -> "its head ${command.head} is off: ${off.reason}"
            topology.heads[command.head] == null ->
                "names a head splice.toml does not declare; name a provider with provider = \"<provider key>\""
            else -> null
        }
    }

    /** A provider that forwards the caller's own Claude login is never on a door command. */
    private fun claudeProblem(provider: String?): String? =
        (
            "names a provider that forwards the caller's own Claude login, which is never on the door; " +
                "name another provider"
            ).takeIf { topology.providers[provider]?.auth?.kind == AuthKind.Client.wire }

    private fun models(name: String, command: DoorCommandConfig): TopologyFinding? =
        command.models?.takeUnless { it == DOOR_MODELS_HEAD || it == DOOR_MODELS_DOOR }?.let {
            TopologyFinding(
                "door.commands.$name.models",
                "must be \"$DOOR_MODELS_HEAD\" or \"$DOOR_MODELS_DOOR\"; both list the same models, so the line can go",
            )
        }

    /** A name another command already runs as: Claude Code's own, or a head's. Two door commands cannot share one,
     *  since each is a key of the same table. */
    private fun name(name: String): TopologyFinding? {
        val why = when {
            name == CLAUDE_COMMAND -> CLAUDE_TAKEN
            topology.heads.any { (key, head) -> (head.claude.command ?: key) == name } ->
                "is a head's command already; give this one another name"
            else -> null
        }
        return why?.let { TopologyFinding("door.commands.$name", it) }
    }
}

// What a door command named `claude` is told: that name is Claude Code's own, which the door already runs.
private const val CLAUDE_TAKEN = "is Claude Code's own command, which the door already runs; give this one another name"

// How a selector prefix ends: `--`, where the provider's own model id starts.
private const val ALIAS_END = "--"
