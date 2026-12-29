// NEW: door-default (docs/specs/door-default.md, decisions 2 and 5). What a launch of `claude` carries while it is on
// the Splice gateway: Claude Code's gateway mode at the gateway, the terminal's key, the window, and the model a
// session starts on, read from the lane and the gateway's lineup at each launch, so a sign-in reaches the next session
// with no restart; and splice's /login (DoorLogin), its file laid in the person's Claude folder where it is missing and
// its hook in the overlay. head-catalog (Nov 19, 2026): no model list rides it; `/model` is the gateway's own list,
// which Claude Code discovers (GatewayModels). Null on the head lane, which launches `claude` on its head with Claude
// Code's own `/model`: the rows that launch added after Claude Code's models (decision 9) are retired. A head's own
// command starts on the same gateway, on its own model (gateway).
package splice.desktop.lane

import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DoorHooks
import splice.client.desktop.DoorPickerRow
import splice.client.desktop.DoorSession
import splice.client.login.DoorLogin
import splice.client.resume.ResumeHookTarget
import splice.core.process.LaunchMarker
import splice.core.topology.AuthKind
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.desktop.GatewayModels
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.launch.recipe.DoorLaunchSpec
import splice.launch.recipe.GatewayAt
import java.util.Locale

internal class ClaudeDoorLaunch(
    private val lane: ClaudeLane,
    private val login: DoorLogin,
    private val log: LogSink,
    private val doorHooks: DoorHooks? = null,
    private val hookTarget: ResumeHookTarget? = null,
) {
    private val ids = GatewayModels()

    public suspend fun launch(): DoorLaunchSpec? {
        if (!lane.onDoor()) return null
        val lineup = lane.lineup()
        return spec(lineup, lane.starting(lineup).first, layLogin = true)
    }

    /** Side-by-side launch (`splice launch claude` / `claude-splice`): always runs on the door and never writes
     *  files into `~/.claude`, keeping default `claude` and its personal login untouched. */
    public suspend fun launchSideBySide(): DoorLaunchSpec {
        val lineup = lane.lineup()
        return spec(lineup, lane.starting(lineup).first, layLogin = false)
    }

    /** custom-provider (cp-command): a launch of a door command on the door whatever lane `claude` is on, running on
     *  the provider [target] (its key). A session starts on that provider's pinned model. It declares the terminal's
     *  window, which every turn the terminal's key sends is scaled to. With its provider out of the door it starts on
     *  no model, as `claude` does with no provider in the door. */
    public suspend fun launchCommand(target: String?): DoorLaunchSpec {
        val lineup = lane.lineup()
        val provider = lineup.providers.firstOrNull { it.key == target }
        return spec(lineup, provider?.let(lineup::pinnedOf)?.ifEmpty { null }, layLogin = true).copy(provider = target)
    }

    /** Deprecated legacy head command fallback (such as `claudex`, `claude-grok`, `claude-kimi`) on a `0.7+`
     *  providers-only topology: routes through the side-by-side door (`layLogin = false`, never modifying `~/.claude`)
     *  on the matching provider's pinned model (or the door's default) with a deprecation notice. Returns null for
     *  unrecognized names so truly unknown commands still report a clear error. */
    public suspend fun launchLegacyHead(command: String, configuredProviders: Set<String>): DoorLaunchSpec? {
        val candidates = legacyProviderCandidates(command, configuredProviders)
        if (candidates.isEmpty()) return null
        val lineup = lane.lineup()
        val matched = candidates.firstNotNullOfOrNull { key ->
            lineup.providers.firstOrNull { it.key.equals(key, ignoreCase = true) }
        }
        val selector = matched?.let(lineup::pinnedOf)?.ifEmpty { null } ?: lane.starting(lineup).first
        val model = selector?.let { ids.idFor(lineup, it) }
        val target = if (model != null) " on $model" else ""
        val notice = "$command is deprecated; running via claude-splice$target. " +
            "Switch to claude-splice (use /model to switch models)."
        // Named while signed out too: its own calls are then refused, never sent to another provider.
        val provider = candidates.firstNotNullOfOrNull { key ->
            configuredProviders.firstOrNull { it.equals(key, ignoreCase = true) }
        }
        return spec(lineup, selector, layLogin = false).copy(notice = notice, provider = provider)
    }

    private fun legacyProviderCandidates(command: String, configuredProviders: Set<String>): List<String> {
        val lower = command.lowercase(Locale.ROOT)
        val known = LEGACY_HEAD_PROVIDERS[lower].orEmpty()
        val stripped = lower.removePrefix("claude-").takeIf { lower.startsWith("claude-") && it.isNotEmpty() }
        val dynamic = listOfNotNull(stripped, lower).filter { candidate ->
            configuredProviders.any { it.equals(candidate, ignoreCase = true) }
        }
        return (known + dynamic).distinct()
    }

    /** The Splice gateway a session of [provider]'s head is pointed at, as `claude`'s is: its address, the terminal's
     *  key and the window the gateway reports every count as a share of, and the head's own [pinned] model as the
     *  gateway lists it. Upgrade (Nov 24, 2026): two heads on one provider each start on their own pin, as on 0.6.4;
     *  the provider's pinned selector (DesktopLineup.pinnedOf: its pin, or its first model when its pin is not in the
     *  gateway) stands only for a head with no pin, or one the gateway does not serve. Null for the model while the
     *  provider is not in the gateway. */
    public suspend fun gateway(provider: String, pinned: String? = null): GatewayAt {
        val lineup = lane.lineup()
        val served = lineup.providers.firstOrNull { it.key == provider }
        val own = served?.let { p -> pinned?.takeIf { it.isNotBlank() }?.let { p.catalog.wrap(it) } }
            ?.takeIf { lineup.find(it) != null }
        val model = (own ?: served?.let(lineup::pinnedOf))?.takeIf { it.isNotEmpty() }?.let { ids.idFor(lineup, it) }
        val servedModels = served?.catalog?.live()?.availableModelIds()?.map {
            ids.idFor(lineup, served.catalog.wrap(it))
        }.orEmpty()
        return GatewayAt(lane.door, lane.key.get(), lane.window(lineup), model, servedModels, provider)
    }

    private fun spec(lineup: DesktopLineup, selector: String?, layLogin: Boolean): DoorLaunchSpec {
        val model = selector?.let { ids.idFor(lineup, it) }
        // Side-by-side launches never touch ~/.claude.
        val (loginHooks, answered) = if (layLogin) laidLogin() else LaidLogin(overlayLoginHooks(), login.isLaid())
        val session = DoorSession(lane.door, lane.key.get(), lane.window(lineup), model, disableLogin = answered)
        val target = hookTarget
        val hooksHelper = doorHooks
        val allHooks = if (target != null && hooksHelper != null) {
            val speedHooks = if (hasChatGpt(lineup)) hooksHelper.speedHooks(target) else emptyMap()
            val startHooks = hooksHelper.sessionStartHooks(target)
            hooksHelper.merge(loginHooks, speedHooks, startHooks)
        } else {
            loginHooks
        }
        return DoorLaunchSpec(
            session.env(),
            session.unset(),
            session.overlay(LaunchMarker.here, LaunchMarker.SPLICE_LAUNCH_KEY, allHooks),
            session.window,
            wallMs = lineup.clientWallMs(),
        )
    }

    private fun hasChatGpt(lineup: DesktopLineup): Boolean =
        lineup.providers.any { it.authKind == AuthKind.ChatgptOAuth.wire }

    /** The picker's rows: the model catalog's, as the door serves them now (DoorCatalog.picker), for a door this
     *  machine shares with another. */
    public fun rowsOf(lineup: DesktopLineup): List<DoorPickerRow> = DoorCatalog(lineup).picker()

    /** splice's /login laid, and the hooks that answer it; none when the disk refuses, said in the log: the session
     *  starts without splice's /login rather than not at all. A /login of the person's in the way is left as it is,
     *  with no hook to catch what they typed, and `splice claude` says so. */
    private fun laidLogin(): LaidLogin = Cancellables.runCatchingCancellable {
        LaidLogin(if (login.lay() == null) login.hooks() else emptyMap(), answered = true)
    }.getOrElse { failure ->
        log("[claude] splice's /login was not laid, so /login is not splice's: ${SafeFailureText.render(failure)}\n")
        LaidLogin(emptyMap(), login.isLaid())
    }

    /** Side-by-side /login hook in the `--settings` overlay alone: writes only into splice's state folder and never
     *  touches `~/.claude`. Catches `/splice:login` (when a plugin exposes it) and bare `/login` whenever splice's
     *  `commands/login.md` is already present in `~/.claude`; without that file, `DISABLE_LOGIN_COMMAND` stays unset
     *  so the user's own `/login` remains reachable while `splice login` / `splice console` open Console Accounts. */
    private fun overlayLoginHooks(): Map<String, List<JsonObject>> = Cancellables.runCatchingCancellable {
        login.hooks()
    }.getOrElse { failure ->
        log("[claude] splice's /login hook was not staged: ${SafeFailureText.render(failure)}\n")
        emptyMap()
    }
}

/** The [hooks] a launch carries for `/login`, and whether a `commands/login.md` answers it ([answered]). Claude Code's
 *  built-in `/login` is turned off only then: with neither, a bare `/login` is an unknown command. */
private data class LaidLogin(val hooks: Map<String, List<JsonObject>>, val answered: Boolean)

// Known pre-0.7.0 head command aliases mapped to their provider keys so installed symlinks stay working with a
// deprecation warning after upgrading to a providers-only topology.
private const val PROV_CODEX = "codex"
private const val PROV_OPENAI = "openai"
private const val PROV_OAI = "oai"
private const val PROV_CHATGPT = "chatgpt"
private const val PROV_GROK = "grok"
private const val PROV_XAI = "xai"
private const val PROV_OPENROUTER = "openrouter"
private const val PROV_FIREWORKS = "fireworks"
private const val PROV_DEEPSEEK = "deepseek"
private const val PROV_DSEEK = "dseek"
private const val PROV_GLM = "glm"
private const val PROV_ZAI = "zai"
private const val PROV_ZHIPU = "zhipu"
private const val PROV_OLLAMA = "ollama"
private const val PROV_LOCAL = "local"
private const val PROV_ANTIGRAVITY = "antigravity"
private const val PROV_AGY = "agy"

private val LEGACY_HEAD_PROVIDERS: Map<String, List<String>> = mapOf(
    "claudex" to listOf(PROV_CODEX, PROV_OPENAI, PROV_CHATGPT, PROV_OAI),
    "claude-codex" to listOf(PROV_CODEX, PROV_OPENAI, PROV_CHATGPT, PROV_OAI),
    "claude-grok" to listOf(PROV_GROK, PROV_XAI),
    "claude-xai" to listOf(PROV_XAI, PROV_GROK),
    "claude-kimi" to listOf("kimi", "moonshot"),
    "claude-openrouter" to listOf(PROV_OPENROUTER),
    "claudeor" to listOf(PROV_OPENROUTER),
    "claudefw" to listOf(PROV_FIREWORKS),
    "claude-fireworks" to listOf(PROV_FIREWORKS),
    "claude-muse" to listOf("muse"),
    "claude-deepseek" to listOf(PROV_DEEPSEEK, PROV_DSEEK),
    "claude-dseek" to listOf(PROV_DSEEK, PROV_DEEPSEEK),
    "claude-glm" to listOf(PROV_GLM, PROV_ZAI, PROV_ZHIPU),
    "claude-zai" to listOf(PROV_ZAI, PROV_GLM, PROV_ZHIPU),
    "claude-ollama" to listOf(PROV_OLLAMA, PROV_LOCAL),
    "claude-local" to listOf(PROV_LOCAL, PROV_OLLAMA),
    "claude-openai" to listOf(PROV_OPENAI, PROV_CODEX, PROV_OAI),
    "claude-oai" to listOf(PROV_OAI, PROV_OPENAI, PROV_CODEX),
    "claude-antigravity" to listOf(PROV_ANTIGRAVITY, PROV_AGY),
    "claude-agy" to listOf(PROV_ANTIGRAVITY, PROV_AGY),
)
