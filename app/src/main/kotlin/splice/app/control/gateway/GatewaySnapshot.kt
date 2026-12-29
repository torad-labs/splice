// Builds the JSON payload for `GET /api/gateway` from the daemon's live door, provider catalog, model serving policy,
// terminal lane, Desktop switch, seatd presence, managed wrapper policy, and gateway config knobs.
package splice.app.control.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.desktop.DaemonDesktop
import splice.client.ManagedFile
import splice.client.ManagedSettings
import splice.core.config.Knob
import splice.core.config.KnobWords
import splice.core.config.SpliceConfig
import splice.core.util.EnvReader
import splice.desktop.DesktopService
import splice.desktop.GatewayModels
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopPrograms
import splice.setup.capability.WrapperSettings
import splice.storage.config.ConfigService
import splice.storage.config.InstallPaths
import splice.storage.install.SeatdOnMachine

internal class GatewaySnapshot {
    private val gatewayModels = GatewayModels()
    private val providerSnapshots = GatewayProviderSnapshots()
    private val managedSettings = ManagedSettings()

    suspend fun build(
        daemon: DaemonDesktop,
        opened: DesktopService,
        config: ConfigService,
    ): JsonObject {
        val lineup = opened.lineup()
        val catalog = DoorCatalog(lineup, daemon.topology.desktop)
        val providers = providerSnapshots.build(daemon, lineup, catalog)
        val totalDiscovered = providers.sumOf { it.totalCount }
        val totalServed = providers.sumOf { it.servedCount }
        val effective = config.getConfig()
        return buildJsonObject {
            put("door_url", opened.claude.door)
            put("control_port", effective.controlPort)
            put("total_discovered_models", totalDiscovered)
            put("total_served_models", totalServed)
            put("switched_off", JsonArray(daemon.off().map { it.json() }))
            put("terminal", terminalJson(opened, lineup, catalog))
            put("desktop", desktopJson(daemon, opened, lineup, catalog))
            put("defaults", defaultsJson(effective))
            put("providers", JsonArray(providers.map { it.json }))
            // Nov 30, 2026: a provider splice.toml declares that the gateway could not build, with why.
            putJsonArray("unbuilt_providers") {
                daemon.servedProviders?.unbuilt().orEmpty().forEach { (key, why) ->
                    addJsonObject {
                        put("key", key)
                        put("reason", why)
                    }
                }
            }
            put("door_models_preview", previewJson(lineup, catalog))
        }
    }

    private fun terminalJson(
        opened: DesktopService,
        lineup: DesktopLineup,
        catalog: DoorCatalog,
    ): JsonObject {
        val (startingSelector, why) = opened.claude.starting(lineup)
        val startingId = startingSelector?.let { gatewayModels.idFor(lineup, it) }
        val startingLabel = startingSelector?.let { labelFor(catalog, it) }
        return buildJsonObject {
            put("lane", opened.claude.lane())
            put("starting_model", startingId)
            put("starting_model_selector", startingSelector)
            put("starting_model_label", startingLabel)
            put("starting_from", why)
            put("door_available", lineup.providers.isNotEmpty())
        }
    }

    private fun desktopJson(
        daemon: DaemonDesktop,
        opened: DesktopService,
        lineup: DesktopLineup,
        catalog: DoorCatalog,
    ): JsonObject {
        val record = opened.desktopRecord()
        val mode = opened.switch.app.mode()
        val other = opened.switch.app.other(record)
        val startingSelector = opened.switch.defaultOf(lineup)
        val startingId = startingSelector?.let { gatewayModels.idFor(lineup, it) }
        val startingLabel = startingSelector?.let { labelFor(catalog, it) }
        val env = daemon.statePaths.envReader
        val seatd = resolveSeatd(env)
        val launch = DesktopPrograms(daemon.statePaths.stateDir, env).launch
        val wrapper = WrapperSettings(managedSettings.reading(env), launch)
        val (policyStatus, policyDetail) = if (opened.switch.app.nativeCode) {
            POLICY_CURRENT to "Native Claude Code through the gateway; no Code-tab wrapper required"
        } else {
            managedPolicySummary(wrapper)
        }
        return buildJsonObject {
            put("enabled", mode == DesktopMode.APP || mode == DesktopMode.STANDARD || mode == DesktopMode.SIDE_BY_SIDE)
            put("mode", mode.wire)
            put("mode_said", mode.said(other))
            put("starting_model", startingId)
            put("starting_model_selector", startingSelector)
            put("starting_model_label", startingLabel)
            put("seatd_installed", seatd.installed)
            if (!seatd.installed) put("seatd_detail", SeatdAdvice.CODE_TAB)
            put("seatd_version", seatd.version)
            put("seatd_source", seatd.source)
            put("seatd_path", seatd.path)
            put("managed_policy_status", policyStatus)
            put("managed_policy_detail", policyDetail)
            put("restart_pending", daemon.restartPending())
        }
    }

    /** The seatd this machine runs (SeatdOnMachine), and whose it is: this release's own copy, an older copy of
     *  splice's, or one the person installed. Only splice's own store names a version without asking the program. */
    internal fun resolveSeatd(env: EnvReader): SeatdPresence {
        val found = SeatdOnMachine(env).find()
            ?: return SeatdPresence(installed = false, version = null, source = SEATD_MISSING, path = null)
        val pinned = InstallPaths(envReader = env).seatdBin?.parent?.fileName?.toString()
        val source = when {
            !found.ours -> SEATD_SYSTEM
            found.version == pinned -> SEATD_BUNDLED
            else -> SEATD_MANAGED
        }
        return SeatdPresence(installed = true, version = found.version, source = source, path = found.seatd.toString())
    }

    internal fun managedPolicySummary(wrapper: WrapperSettings): Pair<String, String> = when {
        wrapper.right -> POLICY_CURRENT to "Code-tab wrapper is current"
        wrapper.state == ManagedFile.Unreadable || wrapper.state is ManagedFile.Unlistable ->
            POLICY_UNREADABLE to "Code-tab wrapper settings at ${wrapper.file} could not be read"
        wrapper.starts ->
            POLICY_PARTIAL to
                "Code-tab wrapper at ${wrapper.file} points to Splice's launcher but needs " +
                "parentSettingsBehavior = \"merge\"; run `splice desktop wrapper --install` to update"
        wrapper.hasOtherWrapper -> {
            val held = wrapper.configuredWrapper
            val detail = if (held != null) {
                "Code-tab wrapper settings at ${wrapper.file} set processWrapper to \"$held\" " +
                    "instead of \"${wrapper.launcherPath}\"; run `splice desktop wrapper --install` to update"
            } else {
                "Code-tab wrapper settings at ${wrapper.file} set processWrapper to a non-text value; " +
                    "run `splice desktop wrapper --install` to update"
            }
            POLICY_OTHER_WRAPPER to detail
        }
        wrapper.hasManagedFile ->
            POLICY_PARTIAL to
                "Code-tab wrapper settings at ${wrapper.file} do not set Splice's processWrapper; " +
                "run `splice desktop wrapper --install` to add it"
        else ->
            POLICY_MISSING to
                "Code-tab wrapper is not installed; run `splice desktop wrapper --install` to install it"
    }

    private fun defaultsJson(effective: SpliceConfig): JsonObject {
        return buildJsonObject {
            put("effort", effective.effort)
            putJsonArray("effort_options") { KnobWords.EFFORT.forEach { add(JsonPrimitive(it)) } }
            put("effort_restart_required", Knob.EFFORT.restartRequired)
            put("reasoning_summary", effective.summary)
            putJsonArray("reasoning_summary_options") { KnobWords.SUMMARY.forEach { add(JsonPrimitive(it)) } }
            put("show_reasoning", effective.showReasoning.name.lowercase())
            putJsonArray("show_reasoning_options") { KnobWords.SHOW_REASONING.forEach { add(JsonPrimitive(it)) } }
            put("replay_reasoning", effective.replayReasoning)
            put("mirror_reasoning", effective.mirrorReasoning)
            put("mirror_reasoning_locked", true)
        }
    }

    private fun previewJson(lineup: DesktopLineup, catalog: DoorCatalog): JsonArray = buildJsonArray {
        gatewayModels.of(lineup, catalog).forEach { model ->
            addJsonObject {
                put("id", model.id)
                put("display_name", model.displayName)
                put("description", model.description)
            }
        }
    }

    private fun labelFor(catalog: DoorCatalog, selector: String): String? =
        (catalog.gateway.discovered + catalog.desktopOnly.discovered)
            .firstOrNull { model ->
                model.gatewayId == selector || model.desktopId == selector || model.rows.any { it.model == selector }
            }
            ?.fact
            ?.label
}

internal data class SeatdPresence(
    val installed: Boolean,
    val version: String?,
    val source: String,
    val path: String?,
)

private const val SEATD_BUNDLED = "bundled"
private const val SEATD_MANAGED = "managed"
private const val SEATD_SYSTEM = "system"
private const val SEATD_MISSING = "missing"

private const val POLICY_CURRENT = "current"
private const val POLICY_PARTIAL = "partial"
private const val POLICY_OTHER_WRAPPER = "other_wrapper"
private const val POLICY_MISSING = "missing"
private const val POLICY_UNREADABLE = "unreadable"
