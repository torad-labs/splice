package splice.core.topology

import java.nio.file.Path

/** One reason a write was refused: the dotted path of the key it concerns and what is wrong. A boot finding can also
 *  come from splice's environment or its saved settings ([origin]), where [path] is the variable or the saved key. */
public data class TopologyFinding(
    val path: String,
    val message: String,
    val line: Int? = null,
    val origin: Origin = Origin.File,
    /** Where the value a finding names can be moved to, when the fix is a move; the fix session offers it. */
    val move: GatewayMove? = null,
) {
    /** Where a finding was read, which says where it is fixed. Until the retry and fold knobs retired in 0.4.0, every
     *  finding was splice.toml's; a retired knob can also be set in splice's environment or in the settings splice
     *  saved in its state folder, and the fix session reads the origin to offer its move. */
    public sealed class Origin {
        /** splice.toml, at the finding's key path and line. */
        public data object File : Origin()

        /** The environment variable [name], which only the shell profile or service that sets it can unset. */
        public data class Environment(val name: String) : Origin()

        /** The setting [key] saved in [file], the state folder's config.json, which the fix session can clear. */
        public data class Saved(val file: Path, val key: String) : Origin()

        /** The mode [name] splice carries (modes/README.md): fixed in its folder, modes/<name>, and the build. */
        public data class Mode(val name: String) : Origin()
    }

    /** True when the finding is splice.toml's own, which the fix session can change in the file. */
    public val inFile: Boolean get() = origin == Origin.File

    /** The finding as one line for a person: the key path, the line it sits on when known, and the reason. */
    public fun text(): String = "$path${line?.let { " (line $it)" }.orEmpty()}: $message"
}

/** Where a value goes to when a finding is fixed by moving it: [key] in the table [table] (both spelled as TOML), with
 *  [value] as written there, or, when it is null, the value of the line the finding names. [keepsSource] leaves that
 *  line where it is; every other move takes it out of where it was. [companions] are keys of that line's table that
 *  move with it, each with the value on its own line: a head's standing prompt is text, file and mode together
 *  (HeadFallbacks), and half of it on the provider would serve another prompt and leave the rest a new warning. */
public data class GatewayMove(
    val table: String,
    val key: String,
    val value: String?,
    val keepsSource: Boolean,
    val companions: List<String> = emptyList(),
) {
    /** Every key the move puts in [table]: [key], then its [companions]. */
    val keys: List<String> get() = listOf(key) + companions

    /** [keys] as a person reads them: `a`, `a and b`, `a, b and c`. */
    val named: String
        get() = keys.dropLast(1).joinToString(", ").let { if (it.isEmpty()) key else "$it and ${keys.last()}" }
}

/** What a write did. A refusal is a value, never a throw: the route answers it as findings. */
public sealed class TopologyWriteResult {
    /** Written, with the backup taken first; null when the request matched the file and nothing moved. */
    public data class Written(val backup: Path?) : TopologyWriteResult()

    /** Refused; splice.toml is byte-identical to before the call. */
    public data class Refused(val findings: List<TopologyFinding>) : TopologyWriteResult()
}

/** Claude Code's own command: kept untouched on the user's personal login; Splice runs side-by-side through
 *  [CLAUDE_SPLICE_COMMAND] or `splice launch claude`. */
public const val CLAUDE_COMMAND: String = "claude"

/** Side-by-side CLI shortcut launching Claude Code on Splice's door without wrapping default `claude`. */
public const val CLAUDE_SPLICE_COMMAND: String = "claude-splice"

// why: docs/specs/peer-messaging.md 2.1 caps a peer name at 32 characters, lowercase, starting with a letter, so it is
// a safe file name, a safe envelope attribute and a safe registry name. The peer store registers by it, and boot holds
// `[daemon] reserved_peer_names` to it.
public const val PEER_NAME_PATTERN: String = "^[a-z][a-z0-9-]{1,31}$"
