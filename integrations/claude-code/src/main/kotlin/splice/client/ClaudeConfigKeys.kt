// NEW: the ~/.claude* path fragments, inherited .claude.json keys, and
// shareable on-disk items. Split from ClaudeConfigMaterializer.kt so
// the writer is not billed for the contract table (concentration, 2026-08-19).
package splice.client

import splice.core.config.UserHome

/** Claude Code's per-working-directory transcript tree below each client state directory. */
public const val CLAUDE_PROJECTS_DIRECTORY: String = "projects"

/** On-disk items a head may share by symlinking into the operator's global ~/.claude/<item>.
 *  `sessions` is the cross-session-messaging peer registry: sharing it is what lets every head's
 *  ListAgents see every other head's sessions (the message sockets are already machine-global).
 *
 *  `projects` is the transcript tree, and the SECOND dispositioned escape from head isolation (V4-64,
 *  re-landed by V4-168 on 2026-09-19 after V4-115 removed it): a session started on one head resumes
 *  on any other because every head's picker lists the same tree. The isolation ruling of 2026-09-17
 *  covers head CONFIGURATION (settings, rosters, hooks, MCP); transcripts are shared session state,
 *  and the operator named their removal a regression. Whether a head shares them is the operator's
 *  share/isolate policy, never a forced link or a forced un-link (ProjectsLink's header). */
internal val sharedLinkItems: List<String> = listOf(
    Keys.SETTINGS_FILE_NAME, "agents", "commands", "skills", "hooks", "plugins", Keys.CLAUDE_MD,
    Keys.MCPS, Keys.SESSIONS, Keys.PROJECTS,
)

/** ~/.claude.json keys carried into a head's isolated state (only when absent locally). */
internal val portKeys: List<String> = listOf(
    "verbose", "showSpinnerTree", "tipsHistory", "effortCalloutV2Dismissed",
    "unpinOpus47LaunchEffort", "unpinOpus48LaunchEffort", "unpinFable5LaunchEffort",
    "opusProMigrationComplete", "sonnet1m45MigrationComplete", Keys.ONBOARDING,
    "lastOnboardingVersion", "autoUpdates", "theme",
)

/** The `~/.claude*` path fragments and `.claude.json` keys are the byte-for-byte state contract with
 *  Claude Code; naming them once keeps the contract in a single place instead of duplicated literals. */
internal object Keys {
    /** The vanilla `~/.claude` dir's name, which core owns (UserHome.CLAUDE_DIR); one alias here keeps this
     *  module's readers on the one spelling without each importing core's config package. */
    const val VANILLA_DIR = UserHome.CLAUDE_DIR
    const val CLAUDE_JSON = splice.core.mcp.CLAUDE_JSON_FILE
    const val SETTINGS_FILE_NAME = "settings.json"
    const val CLAUDE_MD = "CLAUDE.md"
    const val MCPS = "mcps"
    const val MODEL = "model"
    const val AVAILABLE_MODELS = "availableModels"
    const val MODEL_OVERRIDES = "modelOverrides"
    const val STATUS_LINE = "statusLine"
    const val STATUS_LINE_REFRESH = "refreshInterval"

    // why: Claude Code runs the bar's command on its own events, and none comes while a request is open, so a session
    // whose turn waits on a limit could not say so; a half-minute timer costs one small local request a tick.
    const val STATUS_LINE_REFRESH_S = 30

    // The settings file's environment table, which a managed file and an older splice's Desktop entry both write.
    const val ENV = "env"
    const val API_KEY_HELPER = "apiKeyHelper"
    const val OTEL_HEADERS_HELPER = "otelHeadersHelper"
    const val MCP_SERVERS = "mcpServers"
    const val CUSTOM_API_KEY_RESPONSES = "customApiKeyResponses"
    const val ONBOARDING = "hasCompletedOnboarding"
    const val COMMANDS = "commands"
    const val HOOKS = "hooks"
    const val SKILLS = "skills"

    // The file a `/login` command is, under `commands/`: splice's in a head's folder and on the door.
    const val LOGIN_MD = "login.md"
    const val SESSIONS = "sessions"
    const val PROJECTS = CLAUDE_PROJECTS_DIRECTORY
}
