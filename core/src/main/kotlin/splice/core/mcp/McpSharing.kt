// NEW: v0.4.0 FEATURES.md §8 — decides which of the operator's MCP servers splice may host ONCE
// for every session, and rewrites their entries so each head's Claude Code connects to the host
// over HTTP instead of spawning its own copy. Framework-free on purpose: the host itself lives in
// :daemon-control; this planner is the single source of truth both the materializer (what to rewrite)
// and the host (what to spawn) read, so the two can never disagree about a server's identity.
//
// Eligibility is deliberately conservative — a server that is NOT rewritten keeps today's
// behaviour exactly (one process per session), which is the never-below-status-quo floor:
//   - only stdio entries (absent `type`, or "stdio") with a string `command`; http/sse/ws
//     entries already serve many clients and pass through untouched;
//   - no `cwd`, no `${VAR}` expansion in any value (expanded by the CLIENT from its own
//     environment, so two heads may not agree on the result), and no arg/env value that is an
//     existing directory (a project root the server would otherwise be scoped to);
//   - not on the operator's exclude list;
//   - never seen asking its client for roots: the host offers roots and answers none, so a server that
//     depends on them shows itself by asking, and from then on its launch tuple launches per session.
//
// MCP hub step 3 (docs/specs/mcp-hub.md): every stdio server with a command is now CLASSED,
// shared or per session, and the class is decided in this order: the setup answer (share by default, yes or no),
// then evidence that forces per session (a cwd, a ${VAR}, a directory argument, roots asked), then the built-in list
// of servers known to keep state per process, starting with Desktop Commander. A per-session server keeps its
// declared tuple in [McpPlan.perSession], so the hub can start one copy per session in that session's folder with
// that session's environment. Everything else (excluded, unreadable, a web transport, no command) is the server's
// own, not run by the hub.
package splice.core.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.config.Knob
import splice.core.util.SafeFailureText
import java.io.IOException

/** One refusal: the sentence the CLI prints and the key and value the console words. [perSession] says the server
 *  still runs through the hub, one copy per session, rather than not at all. */
private data class Rejected(val words: String, val why: McpWhy, val perSession: Boolean = false)

// why: servers known to keep state per process (mcp-hub.md step 3): one copy shared by every session would mix
// their terminals, their config and their history. Matched by package name, with or without a version.
private val STATEFUL_PACKAGES = setOf("@wonderwhy-er/desktop-commander", "desktop-commander")

/** Answers "is this string an existing directory?" — a seam so eligibility is testable without
 *  a filesystem and so the planner never touches disk in the materializer's abort-free window. */
public fun interface DirectoryProbe {
    public operator fun invoke(candidate: String): Boolean
}

/** Rewrites a head's shared `mcpServers` object before it is written; the materializer's seam. [headKey] is the
 *  command the file is written for: a hosted entry names it in a header, so the host can say which commands use a
 *  server. */
public fun interface McpRewrite {
    public operator fun invoke(global: JsonObject, headKey: String): JsonObject
}

/** The header a hosted entry carries so the host knows which command a session belongs to. */
public const val MCP_HEAD_HEADER: String = "X-Splice-Head"

/** The header an entry for a server the daemon answers itself carries so the server knows who is calling: a mode's
 *  word for its caller (`door`, `head` or `desktop`). */
public const val MCP_CALLER_HEADER: String = "X-Splice-Caller"

private val LOCATION_FLAG =
    Regex("--?(root|roots?-?dir|dir|directory|path|cwd|workspace|project|project-?dir|folder|home|base-?dir|work-?dir)")
private val URL_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
private val VARIABLE = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)""")

/** The setup answer, read at every decision so a change applies to the next connection: true shares every server
 *  that can be shared, false starts one copy per session (MCP hub step 3). */
public fun interface McpShareChoice {
    public fun shared(): Boolean
}

/** The MCP-scoped bearer at plan time; generated client configs must not carry management authority. */
public fun interface McpBearer {
    public operator fun invoke(): String
}

/** Builds the complete passthrough plan when sharing cannot start, preserving every source entry and reason. */
private class UnhostedMcpPlan {
    operator fun invoke(global: JsonObject, reason: String, why: McpWhy): McpPlan =
        McpPlan(emptyMap(), global.keys.associateWith { reason }, global, global.keys.associateWith { why })
}

public class McpSharing(
    public val enabled: Boolean,
    private val exclude: Set<String>,
    /** `http://127.0.0.1:<port>/mcp/` — the host's endpoint prefix; the server name is appended. */
    private val endpointPrefix: String,
    /** Read at plan time, never cached: the key may be minted after this object exists. */
    private val bearer: McpBearer,
    private val isDirectory: DirectoryProbe = DirectoryProbe { false },
    /** The launch tuples a hosted copy has seen asking its client for roots, kept across restarts by the daemon. */
    private val rootsBound: McpRootsVerdicts? = null,
    /** The setup answer (hub step 3), `[daemon] mcp_share`, read at every plan. */
    private val shareByDefault: McpShareChoice = McpShareChoice { true },
    /** Every entry written for a server splice runs carries it, the hub's launch files included. */
    public val callTimeout: McpCallTimeout = McpCallTimeout(Knob.MCP_REQUEST_TIMEOUT_MS::count),
) {
    /** Where a client reaches a server this daemon answers, hosted as a process or answered by the daemon itself. */
    public val endpoint: McpEndpoint = McpEndpoint(endpointPrefix, bearer, callTimeout)

    /** A hosted server asked its client for roots, so it depends on them: no later plan shares its launch tuple,
     *  and every session from the next on starts its own copy, as for a server that names a project directory. */
    public fun rootsAsked(spec: McpServerSpec) {
        roots.record(spec)
    }

    public fun plan(global: JsonObject, headKey: String? = null): McpPlan =
        plan(global.map { (name, entry) -> McpServerInput(name, entry) }, headKey)

    /** Only an explicit registered-service input lets its fixed cwd share one host process. */
    public fun plan(inputs: List<McpServerInput>, headKey: String? = null): McpPlan {
        // A name given twice is one server, its last entry, in every part of the plan.
        val named = inputs.associateBy { it.name }
        val global = JsonObject(named.mapValues { it.value.entry })
        if (!enabled) return unhosted(global, "hosting disabled", McpWhy("hosting_disabled"))
        val hosted = LinkedHashMap<String, McpServerSpec>()
        val passthrough = LinkedHashMap<String, String>()
        val whys = LinkedHashMap<String, McpWhy>()
        val perSession = LinkedHashMap<String, McpServerSpec>()
        // Read once per plan, and only when a server is hosted: an access key that cannot be read leaves every server
        // running in the session that loads it, with the reason, rather than failing the launch that asked.
        val token = lazy { bearer() }
        val rewritten = try {
            buildJsonObject {
                named.forEach { (name, input) ->
                    val spec = eligible(input, Refusals(passthrough, whys, perSession))
                    val entry = input.entry
                    if (spec == null) {
                        put(name, entry)
                    } else {
                        hosted[name] = spec
                        put(name, endpoint.entry(name, headKey, token.value))
                    }
                }
            }
        } catch (e: IOException) {
            val reason = "the MCP access key could not be read (${SafeFailureText.render(e)})"
            return unhosted(global, reason, McpWhy("access_key_unreadable"))
        }
        return McpPlan(hosted, passthrough, rewritten, whys, perSession)
    }

    private val unhosted = UnhostedMcpPlan()
    private val roots: McpRootsVerdicts = rootsBound ?: MemoryMcpRootsVerdicts()

    /** The materializer-facing seam: the rewritten object, nothing else. */
    public fun rewrite(): McpRewrite = McpRewrite { global, headKey -> plan(global, headKey).rewritten }

    /** The spec for [name] as the operator's file declares it now, or null when it is not hosted. */
    public fun hostedSpec(global: JsonObject, name: String): McpServerSpec? = plan(global).hosted[name]

    /** The source-aware counterpart used where the registration origin is available. */
    public fun hostedSpec(inputs: List<McpServerInput>, name: String): McpServerSpec? = plan(inputs).hosted[name]

    /** Where one plan's refusals go: the words, the key and value, and the per-session servers with their tuples. */
    private data class Refusals(
        val reasons: MutableMap<String, String>,
        val whys: MutableMap<String, McpWhy>,
        val perSession: MutableMap<String, McpServerSpec>,
    )

    private fun eligible(input: McpServerInput, out: Refusals): McpServerSpec? {
        val entry = Entry(input.entry as? JsonObject)
        val spec = entry.command?.let {
            McpServerSpec(input.name, it, entry.args, entry.env, entry.cwd, input.provenance)
        }
        val rejection = rejection(input.name, entry, input.provenance) ?: spec?.let(::perProcess)
        if (rejection == null) return spec
        out.reasons[input.name] = rejection.words
        out.whys[input.name] = rejection.why
        if (rejection.perSession && spec != null) out.perSession[input.name] = spec
        return null
    }

    /** Evidence the tuple alone cannot show: it asked for roots, or it is a server known to keep state per process. */
    private fun perProcess(spec: McpServerSpec): Rejected? {
        val stateful = (listOf(spec.command) + spec.args).map { token ->
            val versionAt = token.lastIndexOf('@')
            val bare = if (versionAt > 0) token.substring(0, versionAt) else token
            if (bare.startsWith("@")) bare else bare.substringAfterLast('/')
        }.firstOrNull { it in STATEFUL_PACKAGES }
        return when {
            roots.asked(spec) ->
                Rejected("asks the client for its roots (project-scoped)", McpWhy("roots"), perSession = true)
            stateful != null ->
                Rejected("keeps state per process (one copy per session)", McpWhy("stateful", stateful), true)
            else -> null
        }
    }

    private fun rejection(name: String, entry: Entry, provenance: McpServerProvenance): Rejected? = when {
        name in exclude -> Rejected("excluded by [daemon] mcp_hosting_exclude", McpWhy("excluded"))
        entry.obj == null -> Rejected("entry is not an object", McpWhy("unreadable"))
        entry.malformed != null -> Rejected(entry.malformed, McpWhy("unreadable"))
        else -> launchRejection(entry, provenance)
    }

    private fun launchRejection(entry: Entry, provenance: McpServerProvenance): Rejected? = when {
        entry.type != null && entry.type != "stdio" -> Rejected(
            "transport '${entry.type}' already serves many clients",
            McpWhy("transport", splice.core.mcp.McpRegistryNames().redactUrl(entry.url) ?: entry.type),
        )
        entry.command == null -> Rejected("no command", McpWhy("no_command"))
        !shareByDefault.shared() ->
            Rejected("you chose one copy per session", McpWhy("per_session_choice"), perSession = true)
        entry.obj?.containsKey("cwd") == true && provenance != McpServerProvenance.REGISTERED_SERVICE -> Rejected(
            "has a cwd (session-scoped)",
            McpWhy("cwd", str(entry.obj["cwd"])),
            perSession = true,
        )
        else -> valueRejection(listOf(entry.command) + entry.args, entry.env)?.copy(perSession = true)
    }

    /** A launch value and what a refusal may show of it: an argument itself, but only the name of a variable, whose
     *  value may be a secret. A value that is a folder on this machine is shown as that folder either way. */
    private data class LaunchValue(val text: String, val shown: String)

    private fun valueRejection(argv: List<String>, env: Map<String, String>): Rejected? {
        // Every value is checked bare AND as a flag's payload (`--root=./repo`). A RELATIVE path is
        // resolved by the client against ITS cwd, which the host cannot know, so the classification
        // is fail-closed on shape alone (review 3, 2026-09-13): `.`/`./x`/`../x`, any relative token
        // with a separator that is not an npm scope (`@scope/pkg`) or a URL, and any payload of a
        // flag whose name says it is a location (--root, --dir, --path, --cwd, ...). Only an
        // ABSOLUTE path is probed as an existing directory — the daemon's cwd is the wrong cwd for
        // anything else.
        val candidates = argv.flatMap { listOf(it, it.substringAfter('=', "")) }.map { LaunchValue(it, it) } +
            env.flatMap { (name, value) ->
                listOf(value, value.substringAfter('=', "")).map { LaunchValue(it, "$name=…") }
            }
        val relative = candidates.firstOrNull { looksRelative(it.text) }?.shown
        val located = locationFlag(argv, env)
        val directory = candidates.firstOrNull { it.text.startsWith("/") && isDirectory(it.text) }?.text
        val values = argv + env.values
        val variable = values.firstNotNullOfOrNull { VARIABLE.find(it)?.groupValues?.get(1) }
        return when {
            values.any { it.contains("\${") } -> Rejected(
                "a value expands \${VAR} from the client's environment",
                McpWhy("variable", variable),
            )
            relative != null -> Rejected(
                "names the relative path '$relative' (project-scoped)",
                McpWhy("relative_path", relative),
            )
            located != null -> Rejected(
                "'$located' names a location relative to the client (project-scoped)",
                McpWhy("location_flag", located),
            )
            directory != null -> Rejected(
                "names the directory '$directory' (project-scoped)",
                McpWhy("directory", directory),
            )
            else -> null
        }
    }

    /** A location flag with its payload — the `=` half OR the argument after it (`--root repo`): either way the
     *  value is a path the client resolves, so the pair is refused (review 4). A variable's value is no argument, so
     *  it has only the `=` half. */
    private fun locationFlag(argv: List<String>, env: Map<String, String>): String? =
        argv.withIndex().firstNotNullOfOrNull { (i, argument) ->
            when {
                !LOCATION_FLAG.matches(argument.substringBefore('=')) -> null
                argument.contains('=') -> argument
                else -> argv.getOrNull(i + 1)?.let { "$argument $it" }
            }
        } ?: env.entries
            .firstOrNull { (_, value) -> value.contains('=') && LOCATION_FLAG.matches(value.substringBefore('=')) }
            ?.let { (name, _) -> "$name=…" }

    private fun looksRelative(value: String): Boolean = when {
        value.substringBefore('/').let { it == "." || it == ".." } -> true
        value.startsWith("/") || value.startsWith("@") || value.startsWith("-") -> false
        URL_SCHEME.containsMatchIn(value) -> false
        else -> value.contains('/')
    }

    /** One `mcpServers` entry read once; every field nullable so a malformed entry rejects in words. */
    private inner class Entry(val obj: JsonObject?) {
        val type: String? = obj?.let { str(it["type"]) }
        val command: String? = obj?.let { str(it["command"]) }
        val url: String? = obj?.let { str(it["url"]) }
        val cwd: String? = obj?.let { str(it["cwd"]) }
        val args: List<String> = (obj?.get("args") as? JsonArray)?.mapNotNull { str(it) } ?: emptyList()
        val env: Map<String, String> =
            (obj?.get("env") as? JsonObject)?.mapNotNull { (k, v) -> str(v)?.let { k to it } }?.toMap() ?: emptyMap()
        val malformed: String? = when {
            obj?.containsKey("type") == true && type == null -> "malformed transport type"
            obj?.containsKey("args") == true &&
                (obj["args"] !is JsonArray || (obj["args"] as JsonArray).any { str(it) == null }) ->
                "malformed args (expected only strings)"
            obj?.containsKey("env") == true &&
                (obj["env"] !is JsonObject || (obj["env"] as JsonObject).values.any { str(it) == null }) ->
                "malformed env (expected string values)"
            else -> null
        }
    }

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** In-memory roots verdicts for planners with no state directory. */
internal class MemoryMcpRootsVerdicts : McpRootsVerdicts {
    private val digests: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun asked(spec: McpServerSpec): Boolean = spec.tupleDigest() in digests

    override fun record(spec: McpServerSpec) {
        digests.add(spec.tupleDigest())
    }
}
