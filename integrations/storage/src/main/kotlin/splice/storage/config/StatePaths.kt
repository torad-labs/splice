// PORT-OF: server/src/config.mjs statePaths/stateDir/logsDir @ pre-public-port-baseline — invariants: the
// state ROOT is splice's own (`~/.splice`), the pre-0.4 root is ADOPTED IN PLACE when it is the only
// one on the box, and this file is the ONLY place either root literal may appear (ast-grep wall).
//
// WHY THE ROOT MOVED (V4-177, 2026-09-20). Nobody chose `~/.claude-codex` for splice: it is the
// isolated config dir of the upstream Node proxy this was ported from (.docs/PROVENANCE.md:62-63), and it
// stuck because the header here used to declare the paths an EXTERNAL CONTRACT — "an out-of-repo HUD
// reads codex-usage.json / codex-ratelimit.json / claudex-compact-stats.jsonl byte-identically".
// That consumer is gone, measured rather than assumed: the live statusline (~/.claude/statusline.sh,
// wired at ~/.claude/settings.json:113-116) contains zero references to any of those names, to this
// directory, or to splice at all, and the only readers of the three filenames left anywhere are this
// repo's own UsageTest.kt:162 and CompactTest.kt:182. With the consumer dead the blocker died with
// it, and a product called splice whose state lives under a different project's name is the first
// thing a new user trips on — the repo is going public.
//
// WHY ADOPTION AND NOT A MOVE. Existing installs hold live state under the old root: the mgmt-key,
// daemon.lock, config.json, every head's perf/usage/economics files and V4-174's owner-only trace
// dir. Defaulting to the new root and starting empty would look, to the operator, exactly like a
// daemon that lost every head's history — so when the new root has no state dir and the old one
// does, the old one IS the state dir, unmoved. A DIRECTORY IS NOT STATE (2026-10-04): a sandboxed
// process that could not see the old root created an empty `.splice/state`, and the
// next restart took it, minted a fresh mgmt-key and read every head's history as empty — the
// outcome this paragraph predicts. So when BOTH state dirs exist, the mgmt-key decides: a current
// one proven to hold none, beside an old one proven to hold it, is passed over, and doctor names it
// ([passedOverDir]). Nothing is copied, nothing is deleted, and no upgrade
// can half-finish: the decision is re-derived from the filesystem on every construction, so it is
// the same answer for the daemon, the CLI and `splice-launch` without any of them coordinating.
// [origin] and [unmigratedLegacyDir] are that decision made READABLE, because an operator who cannot
// see which root is live cannot tell adoption from data loss (doctor prints both).
//
// The three legacy FILENAMES below (codex-usage.json, codex-ratelimit.json,
// claudex-compact-stats.jsonl) are a SEPARATE question from the directory and deliberately not
// touched here: renaming them would strand usage history for a reason no measurement supports yet.
package splice.storage.config

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.ProcessEnv
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths

/** splice's own state root under $HOME. The default since v0.4.0. */
internal const val SPLICE_STATE_HOME: String = ".splice"

/** The pre-0.4 state root, inherited from the upstream port. Read only when it is the one on disk. */
internal const val LEGACY_STATE_HOME: String = ".claude-codex"

/** Points the state dir anywhere; wins over everything but an explicit `baseOverride`. */
public const val STATE_DIR_ENV: String = "SPLICE_STATE_DIR"

/** The pre-0.4 spelling of [STATE_DIR_ENV]. Still honoured — hermetic tests, `splice-launch` and
 *  anyone scripting it set it — but [STATE_DIR_ENV] is the name that will outlive it. */
internal const val LEGACY_STATE_DIR_ENV: String = "CLAUDEX_STATE_DIR"

/** V4-260: a Codex head's code-mode records (CodexCodeModeStore: the model's scripts, tool calls and
 *  their results) were `<head key>` plus this, in the state dir. Since V4-340 that single file is only
 *  read, once, and its conversations carried into [CODE_MODE_DIR]; the sweep still removes one it finds
 *  when code mode is off or the head is gone. */
public const val CODE_MODE_STATE_SUFFIX: String = "-code-mode.json"

/** V4-340: a head's code-mode records, one owner-only file per conversation, are in this directory of the
 *  head's own `heads/<key>/`. One spelling for the arm that writes them and the sweep that removes them
 *  when code mode is off. */
public const val CODE_MODE_DIR: String = "code-mode"

/** The Responses dialect keeps each conversation's encrypted reasoning in this directory of the head's own
 *  `heads/<key>/`. One spelling for the dialect that writes it and Your data, which counts and clears it. */
public const val REASONING_DIR: String = "reasoning"

/** The Responses dialect keeps each conversation's native message phases (which of an assistant message's two parts
 *  the provider named it) in this directory of the head's own `heads/<key>/`, beside [REASONING_DIR] and written
 *  whether or not the head runs the reasoning cache. One spelling for the dialect that writes it and Your data,
 *  which clears it with a history cut. */
public const val ASSISTANT_PHASES_DIR: String = "assistant-phases"

/** The page `splice console` writes in the state folder and opens (ConsoleCommand). Until Oct 26, 2026 its address
 *  carried the management key, so a key rotation deletes it too (KeyRotation). One spelling for both. */
public const val CONSOLE_LAUNCH_PAGE: String = "console-open.html"

/** The page the removed `splice dashboard` wrote, with the management key in its redirect. Nothing writes it any
 *  more; `splice console` and a key rotation delete the one an older splice left. */
public const val DASHBOARD_PAGE: String = "dashboard-open.html"

private const val STATE_LEAF: String = "state"

/** The daemon's management key, the one file only an install that has run holds: the evidence of state. */
private const val MGMT_KEY: String = "mgmt-key"

/** The basic attribute a probe asks for: a root must be a directory, the mgmt-key a regular file. */
private const val DIRECTORY: String = "isDirectory"
private const val FILE: String = "isRegularFile"

// Only StatePaths resolves a state root; an ast-grep wall holds everyone else to it (V4-177). StateRootTest builds
// every filesystem shape out of the names above rather than out of literals, so its table cannot quietly test a root
// the production code stopped using. :app's tests spell the two roots locally on purpose and assert StatePaths agrees
// on a clean home, which fails loudly on divergence.

/** How [StatePaths.stateDir] got its value — the fact doctor reports, so an adopted legacy root is
 *  never mistaken for a daemon that came up with an empty one. */
public enum class StateDirOrigin {
    /** A caller passed the path in (tests, and the control plane's per-fixture paths). */
    OVERRIDE,

    /** [STATE_DIR_ENV] or [LEGACY_STATE_DIR_ENV] named it. */
    ENVIRONMENT,

    /** `$HOME/.splice/state` — the current layout. */
    DEFAULT,

    /** `$HOME/.claude-codex/state` — adopted in place because the current layout has no state dir. */
    ADOPTED_LEGACY,
}

/**
 * What a probe of a candidate state root actually found — THREE answers, not two.
 *
 * `Files.exists` is two-valued by its own contract: "if this method returns false then the file
 * does not exist OR ITS EXISTENCE CANNOT BE DETERMINED". Adoption keyed off that, so a legacy root
 * holding the entire install's history but sitting behind a non-traversable parent (a `sudo` run
 * that left it root-owned, a stale NFS handle, a unit that sets a different HOME) read as ABSENT —
 * and the daemon minted a fresh mgmt-key in a new root while every head's history read as empty.
 * Worse, [StatePaths.unmigratedLegacyDir] gated on the same failing probe, so doctor's state-layout
 * row went silent in precisely the case it was built to speak in, and the box told a clean-install
 * story about an install that was not clean.
 *
 * This is the proven-absence law the module already follows one directory away — `MgmtKeyRead`
 * exists because `String?` conflated absent with unreadable for the mgmt-key, and WrappedHead names
 * it. The decision that picks where the whole product's state lives now follows it too: only
 * [NoSuchFileException] is positive evidence of absence.
 *
 * [Unusable] also covers a NON-DIRECTORY at a root path, which `Files.exists` called true and the
 * shell copies' `[ -d ]` called false — a divergence with no arm in any table until it had one.
 *
 * The same three answers probe the mgmt-key inside a state dir (2026-10-04), where [Found] means a
 * regular file: a key that cannot be stat-ed may be there, so it is no more absent than a root is.
 */
internal sealed class RootProbe {
    /** The kind asked for: a real directory for a root, a regular file for the mgmt-key. */
    data object Found : RootProbe()

    /** Proven absent. The only answer that may trigger adoption or a clean start. */
    data object Absent : RootProbe()

    /** There, and not usable — a regular file at the root path, or a probe that failed. NEVER
     *  read as absent, because the difference is the operator's whole history. [unresolved] is the
     *  probe that failed: the path was never inspected, so whether state is behind it is unknown. */
    data class Unusable(val reason: String, val unresolved: Boolean) : RootProbe()
}

public class StatePaths(
    baseOverride: Path? = null,
    /** The environment these paths were resolved under: the daemon's, read again by what lives beside splice's state,
     *  such as Claude Desktop's configuration. */
    public val envReader: EnvReader = ProcessEnv,
    /** The client home does not move when state is relocated to another directory or volume. */
    public val homeDir: Path = UserHome.dir(envReader),
) {
    private val fromEnv: Path? =
        pathOrNull(envReader(STATE_DIR_ENV)) ?: pathOrNull(envReader(LEGACY_STATE_DIR_ENV))

    public val claudeDir: Path = homeDir.resolve(UserHome.CLAUDE_DIR)

    /** Extension sources follow HOME, never a legacy or overridden state directory. */
    public val modSource: Path = Path.of(SPLICE_STATE_HOME, "mods")
    public val globalMods: Path = homeDir.resolve(modSource)

    /** A trusted project's own MCP service records, relative to its folder: the layout of `<state>/mcp-services`. */
    public val projectServices: Path = Path.of(SPLICE_STATE_HOME, "mcp-services")

    private val defaultDir: Path = homeDir.resolve(SPLICE_STATE_HOME).resolve(STATE_LEAF)

    private val legacyDir: Path = homeDir.resolve(LEGACY_STATE_HOME).resolve(STATE_LEAF)

    /** Probed only when the answer can matter: an explicit path or an environment variable settles
     *  the root without touching the filesystem, which is what keeps hermetic callers at zero stats. */
    private val probed: Boolean = baseOverride == null && fromEnv == null

    private val defaultProbe: RootProbe? = if (probed) probe(defaultDir, DIRECTORY) else null

    private val legacyProbe: RootProbe? = if (probed) probe(legacyDir, DIRECTORY) else null

    /** The keys are read only in the one shape the directories cannot settle, both state dirs present,
     *  and the pre-0.4 key only once the current one is proven absent: a healthy box stats no key. */
    private val defaultKeyProbe: RootProbe? = if (defaultProbe is RootProbe.Found && legacyProbe is RootProbe.Found) {
        probe(defaultDir.resolve(MGMT_KEY), FILE)
    } else {
        null
    }

    private val legacyKeyProbe: RootProbe? =
        if (defaultKeyProbe is RootProbe.Absent) probe(legacyDir.resolve(MGMT_KEY), FILE) else null

    /** Adoption needs POSITIVE evidence on both sides: the current root proven absent, and the
     *  pre-0.4 one proven to be a directory. An unreadable or non-directory root satisfies neither,
     *  so it can no longer be silently treated as "not there" — it surfaces as [rootProbeFault]. */
    private val onlyLegacy: Boolean = defaultProbe is RootProbe.Absent && legacyProbe is RootProbe.Found

    /** The same law with the mgmt-key as the evidence: the current state dir proven to hold none (so
     *  [legacyKeyProbe] was read at all), the pre-0.4 one proven to hold it. */
    private val emptyBesideKeyed: Boolean = legacyKeyProbe is RootProbe.Found

    private val adoptLegacy: Boolean = onlyLegacy || emptyBesideKeyed

    public val origin: StateDirOrigin = when {
        baseOverride != null -> StateDirOrigin.OVERRIDE
        fromEnv != null -> StateDirOrigin.ENVIRONMENT
        adoptLegacy -> StateDirOrigin.ADOPTED_LEGACY
        else -> StateDirOrigin.DEFAULT
    }

    public val stateDir: Path = baseOverride ?: fromEnv ?: if (adoptLegacy) legacyDir else defaultDir

    /** The pre-0.4 state dir when it is on disk and is NOT the one in use — history this daemon is
     *  no longer reading. Null whenever there is nothing to say: no legacy dir, or it IS the live
     *  one ([origin] says so), or a caller pointed the state dir somewhere explicitly, in which case
     *  the old root is not "unmigrated", it is simply not theirs. */
    public val unmigratedLegacyDir: Path? = legacyDir.takeIf {
        origin == StateDirOrigin.DEFAULT && legacyProbe is RootProbe.Found
    }

    /** The current layout's state dir when it exists, holds no mgmt-key, and was passed over for the
     *  pre-0.4 one that does. Doctor names it: a key minted in it, by a process that cannot see the
     *  pre-0.4 root, is the one thing that would move the next start onto it. */
    public val passedOverDir: Path? = defaultDir.takeIf { emptyBesideKeyed }

    /** V4-177: a candidate root that could not be RULED OUT, as a sentence naming the path and what
     *  was wrong — null when both roots gave a definite answer, and null whenever a caller named the
     *  state dir itself (nothing was probed, so there is nothing to report).
     *
     *  This exists because the dangerous case is silent by nature: a daemon that cannot READ the
     *  pre-0.4 root looks exactly like a daemon on a fresh box, and the remedy an operator reaches
     *  for when history appears lost is to delete and re-init, which destroys what was never gone.
     *  Doctor turns this into a WARN naming the path. */
    public val rootProbeFault: String? = listOf(
        defaultDir to defaultProbe,
        legacyDir to legacyProbe,
        defaultDir.resolve(MGMT_KEY) to defaultKeyProbe,
        legacyDir.resolve(MGMT_KEY) to legacyKeyProbe,
    ).mapNotNull { (path, probe) -> (probe as? RootProbe.Unusable)?.let { "$path ${it.reason}" } }
        .joinToString("; ").takeIf { it.isNotEmpty() }

    /** Why a FIRST start must not happen yet, as a sentence naming paths only — null whenever
     *  one may. With the pre-0.4 root or its key unreadable, neither adoption arm can fire and [stateDir] falls to
     *  the current layout; a mgmt-key minted there is permanent, because once it exists the key decides above and
     *  keeps the current root live after access to the pre-0.4 one comes back, so that history and every
     *  bearer it issued stay out of reach while its files sit untouched. Only a probe that FAILED refuses: a
     *  fresh box (proven absent) and a file at the path (inspected, holds no state) still start, and a
     *  current root that already holds its key is never asked, since [MgmtKey] reads the key before minting. */
    public val freshStartRefusal: String? = listOf(legacyProbe, legacyKeyProbe)
        .firstNotNullOfOrNull { probe -> (probe as? RootProbe.Unusable)?.takeIf { it.unresolved } }
        ?.let {
            "the pre-0.4 state dir $legacyDir ${it.reason}; splice will not start a new installation in $defaultDir " +
                "until it can be inspected, because a new management key would hide that state dir's history and " +
                "revoke its bearers for good. Restore access to $legacyDir, or set $STATE_DIR_ENV to choose a state " +
                "dir, then start again"
        }

    public val rootDir: Path = stateDir.parent ?: stateDir

    /** v0.4.0 review: the directories splice owns outright and holds owner-only, parent first. The
     *  ROOT is one only when splice chose it ([StateDirOrigin.DEFAULT], [StateDirOrigin.ADOPTED_LEGACY]):
     *  it holds the compact-stats files, which sat at 664 under a 775 root while state/ was 0700. A
     *  state dir a caller or a variable named has a parent that is theirs, often `$HOME`. */
    public val ownedDirs: List<Path> = listOfNotNull(
        rootDir.takeIf { origin == StateDirOrigin.DEFAULT || origin == StateDirOrigin.ADOPTED_LEGACY },
        stateDir,
    )

    public val logsDir: Path = rootDir.resolve("logs")

    public val configFile: Path = stateDir.resolve("config.json")

    public val mgmtKeyFile: Path = stateDir.resolve(MGMT_KEY)

    public val daemonLockFile: Path = stateDir.resolve("daemon.lock")

    /** desktop-door: the key Claude Desktop's door opens to, owner-only, and the door's own record (whether it is on,
     *  its default model and window, what `splice desktop on` replaced in the settings file, and its last turn). */
    public val desktopKeyFile: Path = stateDir.resolve("desktop-key")

    public val desktopFile: Path = stateDir.resolve("desktop.json")

    /** door-default: the key the terminal's `claude` opens the same door with, owner-only, and the record of which lane
     *  `claude` is on (the choice `splice claude door` or `head` made, the model a session starts on, its window). */
    public val terminalKeyFile: Path = stateDir.resolve("terminal-key")

    /** ChatGPT (Splice): the key the ChatGPT app opened by `splice launch chatgpt-desktop` presents, owner-only. */
    public val chatgptKeyFile: Path = stateDir.resolve("chatgpt-key")

    public val claudeLaneFile: Path = stateDir.resolve("claude-lane.json")

    /** The Claude Desktop policy values the person set in the console (Settings, Desktop policy), owner-only: laid
     *  over splice's default policy in every configuration splice gives Desktop (DesktopPolicyLayers). */
    public val desktopPolicyOverridesFile: Path = stateDir.resolve("desktop-policy-overrides.json")

    /** Which program a Claude Desktop session runs on for each model prefix (DesktopHarnesses): the choices the person
     *  made in the console and the whole map they come to, owner-only, for any Desktop session launcher to read. */
    public val desktopHarnessesFile: Path = stateDir.resolve("desktop-harnesses.json")

    /** Signed mid-turn steering mailbox state for Desktop project chats: accepted one-time IDs, payload digests, and
     *  delivery states (`handed`, `entered`, `missed`, `not_active`, `unknown`) with no message text or keys. */
    public val desktopSteerFile: Path = stateDir.resolve("desktop-steer.json")

    /** Signed Project messages awaiting a native turn, separate from legacy best-effort steering. */
    public val projectInbox: Path = stateDir.resolve("project-inbox")

    /** The model catalog: every model a signed-in, configured provider's own list publishes, credential-free,
     *  written when a daemon start, a sign-in, a sign-out or a provider-list change alters what it holds (CatalogFile).
     *  One spelling for the writer and every reader. */
    public val modelCatalogFile: Path = stateDir.resolve("model-catalog.json")

    /** door-default: the hook that answers splice's /login in a `claude` session on the door (DoorLogin). */
    public val doorLoginDir: Path = stateDir.resolve("door-login")

    /** Terminal launch profiles (issue #791): where a `[launch.profiles.<name>]` with no `dir` keeps its Claude folder,
     *  `<root>/launch-profiles/<name>`, which `splice launch claude --profile <name>` rebuilds before each launch. */
    public val launchProfilesDir: Path = rootDir.resolve("launch-profiles")

    /** V4-174: where a traced head's day files live (`<head>-YYYY-MM-DD.jsonl`), owner-only. ONE
     *  path for the daemon that writes them and the `splice trace` verb that reads them. */
    public val traceDir: Path = stateDir.resolve("trace")

    /** V4-284: the console's backups of splice.toml (TopologyWriter), owner-only. Here, not beside
     *  splice.toml, whose directory can be linked into a dotfiles repo. */
    public val configBackupsDir: Path = stateDir.resolve("config-backups")

    /** What the last upgrade changed on this machine and what it left to the person, as `splice upgrade --report`
     *  prints it. One file: the report for the release the machine is on. */
    public val upgradeReportFile: Path = stateDir.resolve("upgrade-report.json")

    /** head-catalog: what retiring a head moved out of its command link and its Claude folder, one dated backup per
     *  retirement under the head's key (`splice claude retire`), which `splice claude restore` puts back. */
    public val headBackupsDir: Path = stateDir.resolve("head-backups")

    /** Byte-exact session originals kept before cross-head rewrites, outside Claude Code's projects tree. */
    public val transcriptOriginalsDir: Path = stateDir.resolve("transcript-originals")

    /** Where each session changed model: one owner-only file per session, written when a move gives rows a model. */
    public val modelMovesDir: Path = stateDir.resolve("model-moves")

    /** Which moves are in flight and what folder each carries the operator's trust for: one owner-only file per
     *  session, written when the person presses and removed when the move ends, either way (MovingTrust). */
    public val movingTrustDir: Path = stateDir.resolve("moving-trust")

    /** Server mode on a laptop (docs/specs/server-mode.md, F2): what `splice login <server>` keeps of each server it
     *  signed in to, the key apart in an owner-only file of its own that the session's apiKeyHelper prints. */
    public val serverLoginsDir: Path = stateDir.resolve("server-logins")

    /** Raw MCP tool results privately correlated with the code-mode callback that the client actually executed. */
    public val mcpToolResultsDir: Path = stateDir.resolve("mcp-tool-results")

    /** Per-head stat files. The codex/grok names are a frozen legacy contract kept for CONTINUITY,
     *  not for an external reader (the header's own words — the HUD that justified them is gone, and
     *  renaming them now would strand usage history for no measured gain); new heads derive
     *  `<head>-usage.json` / `<head>-ratelimit.json`. The claudex/claude-grok topology keys MAP to
     *  the legacy names (audit 2026-07-18: key-derived names froze the HUD). */
    public fun usageFile(headKey: String): Path = stateDir.resolve("${legacyStatKey(headKey)}-usage.json")

    public fun ratelimitFile(headKey: String): Path = stateDir.resolve("${legacyStatKey(headKey)}-ratelimit.json")

    public fun quotaFile(headKey: String): Path = stateDir.resolve("${legacyStatKey(headKey)}-quota.json")

    private fun legacyStatKey(headKey: String): String = when (headKey) {
        "codex", "claudex" -> "codex"
        "grok", "claude-grok" -> "grok"
        else -> headKey
    }

    /** IO-006: the codex/claudex (and grok/claude-grok) aliasing above is deliberate migration
     *  continuity — a renamed head keeps its usage history instead of starting a fresh empty file.
     *  But two of [headKeys] mapping to the SAME legacy key means two heads write the same
     *  usage/ratelimit files with no cross-process coordination if both run at once. Same idiom as
     *  Topology.portCollisions: name the collision rather than let it silently race. */
    public fun usageKeyCollisions(headKeys: Collection<String>): Map<String, List<String>> =
        headKeys.groupBy(::legacyStatKey).filterValues { it.size > 1 }

    /** Per-turn perf telemetry JSONL (bottleneck instrument) — additive, not a frozen HUD name. */
    public fun perfStatsFile(headKey: String): Path = stateDir.resolve("$headKey-perf.jsonl")

    /** Where every head's retired perf generations are archived (PerfStats' rotation archive, named
     *  per head by PerfArchiveName), so history past the live file and its `.1` is kept rather than
     *  discarded on the next rotation. One directory: the names already carry the head. */
    public val perfArchiveDir: Path = stateDir.resolve("perf-archive")

    /** Numeric instrumentation has separate retention from the legacy request ledger. */
    public val perfAggregatesDir: Path = stateDir.resolve("perf-aggregates")
    public val perfEvidenceDir: Path = stateDir.resolve("perf-evidence")
    public val perfProfilesDir: Path = stateDir.resolve("perf-profiles")
    public val perfObjectivesFile: Path = stateDir.resolve("perf-objectives.json")
    public val perfConfigurationFile: Path = stateDir.resolve("perf-configuration.json")

    /** Hourly token-economics rollup (quota instrument) — additive, not a frozen HUD name. */
    public fun economicsFile(headKey: String): Path = stateDir.resolve("$headKey-economics.json")

    /** Each client session's running total (V4-244, SessionTotals) — additive, not a frozen HUD name. */
    public fun sessionTotalsFile(headKey: String): Path = stateDir.resolve("$headKey-session-totals.json")

    /** The per-session client windows a head learned from status-line posts (ClientWindows): a warm
     *  start across daemon restarts, re-taught by the next post. */
    public fun clientWindowsFile(headKey: String): Path = stateDir.resolve("$headKey-client-windows.json")

    /** 2026-09-22: the models a head's provider endpoint last published (RosterCache), so a start
     *  where the endpoint does not answer keeps the models discovered before instead of shrinking the
     *  picker back to splice.toml's rows — and refusing every turn a session was already running on a
     *  discovered model. */
    public fun modelRosterFile(headKey: String): Path = stateDir.resolve("$headKey-models.json")

    /** gpt-speed: each Claude Code session's speed and its last turn's model (SessionSpeeds), daemon-wide, since a
     *  session id names one session whichever head runs it. */
    public val sessionSpeedsFile: Path = stateDir.resolve("session-speeds.json")

    /** Nov 12, 2026: the price table as the project's main branch last served it (PriceRefresh), read at a start
     *  ahead of the copy in the build when it is not older. */
    public val publishedRatesFile: Path = stateDir.resolve("published-rates.tsv")

    /** V4-260: the directory holding every head's [compactionRecordingsDir], one per head key. */
    public val compactionsDir: Path = stateDir.resolve("compactions")

    /** V4-216: a head's finished compaction answers, kept for the client's byte-identical retry
     *  (FileCompactionRecordings), owner-only: each file is a summary of the user's conversation. */
    public fun compactionRecordingsDir(headKey: String): Path = compactionsDir.resolve(headKey)

    /** V4-334: one directory per head key, `heads/<key>/`, for what that head's provider keeps across a
     *  restart (ProviderTuning.stateDir), named by the provider inside it: the Responses dialect keeps
     *  each conversation's encrypted reasoning under `reasoning/`, owner-only. A property and a resolve
     *  at the arms rather than a function here: StatePaths sits at detekt's function ceiling. */
    public val headsDir: Path = stateDir.resolve("heads")

    /** Installed TypeScript mods and their runtime state, isolated with the daemon's state root. */
    public val modsDir: Path = stateDir.resolve("mods")

    /** Compact-stats JSONL lives in the ROOT dir (not state/) — legacy layout, kept with the names.
     *  The two legacy names are irregular on purpose (claudex-…, claude-grok-…); overridable per head. */
    public fun compactStatsFile(headKey: String, nameOverride: String? = null): Path {
        val name = nameOverride ?: when (headKey) {
            "codex", "claudex" -> "claudex-compact-stats.jsonl"
            "grok" -> "claude-grok-compact-stats.jsonl"
            else -> "$headKey-compact-stats.jsonl"
        }
        return rootDir.resolve(name)
    }

    /** An env var that is set but EMPTY is not an answer: `SPLICE_STATE_DIR=` in a unit file or a
     *  shell export would otherwise resolve to the process working directory and silently put the
     *  mgmt-key and every head's history wherever the daemon happened to start. Fall through to the
     *  next source, exactly as an unset variable does. */
    private fun pathOrNull(raw: String?): Path? = raw?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }

    /** Three answers: absent, usable, or a real failure. Use a typed catch rather than `getOrNull()`
     *  because the whole point is to KEEP the distinction the collapse would throw away. [kind] is
     *  the attribute that makes the path [RootProbe.Found]: [DIRECTORY] for a root, [FILE] for a key. */
    private fun probe(path: Path, kind: String): RootProbe {
        if (Files.notExists(path)) return RootProbe.Absent
        return try {
            val found = Files.readAttributes(path, "basic:$kind")[kind] == true
            val wrongKind = if (kind == FILE) "is not a file" else "is not a directory"
            if (found) RootProbe.Found else RootProbe.Unusable(wrongKind, unresolved = false)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("state_paths.probe_disappeared", failure)
            RootProbe.Absent
        } catch (failure: IOException) {
            RootProbe.Unusable("could not be read (${SafeFailureText.render(failure)})", unresolved = true)
        }
    }
}
