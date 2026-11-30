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
import splice.app.capability.WrapperSettings
import splice.app.desktop.DaemonDesktop
import splice.app.desktop.DesktopService
import splice.app.desktop.GatewayModels
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DoorCatalog
import splice.app.desktop.setup.DesktopMode
import splice.app.desktop.setup.DesktopPrograms
import splice.client.ManagedFile
import splice.client.ManagedSettings
import splice.core.config.ConfigService
import splice.core.config.Knob
import splice.core.config.KnobWords
import splice.lifecycle.seatd.SeatdInstaller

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
            put("terminal", terminalJson(opened, lineup, catalog))
            put("desktop", desktopJson(daemon, opened, lineup, catalog))
            put("defaults", defaultsJson(config))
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
            put("door_models_preview", previewJson(lineup))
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
        val seatd = SeatdInstaller(env).installed()
        val launch = DesktopPrograms(daemon.statePaths.stateDir, env).launch
        val wrapper = WrapperSettings(managedSettings.reading(env), launch)
        val (policyStatus, policyDetail) = managedPolicySummary(wrapper)
        return buildJsonObject {
            put("enabled", mode == DesktopMode.APP || mode == DesktopMode.STANDARD)
            put("mode", mode.wire)
            put("mode_said", mode.said(other))
            put("starting_model", startingId)
            put("starting_model_selector", startingSelector)
            put("starting_model_label", startingLabel)
            put("seatd_installed", seatd != null)
            put("seatd_version", seatd?.version)
            put("managed_policy_status", policyStatus)
            put("managed_policy_detail", policyDetail)
            put("restart_pending", daemon.restartPending())
        }
    }

    private fun managedPolicySummary(wrapper: WrapperSettings): Pair<String, String> = when {
        wrapper.right -> POLICY_CURRENT to "Managed wrapper policy is current"
        wrapper.state == ManagedFile.Unreadable || wrapper.state is ManagedFile.Unlistable ->
            POLICY_UNREADABLE to "Managed settings could not be read"
        wrapper.starts -> POLICY_PARTIAL to "Managed settings need merge policy update"
        else -> POLICY_MISSING to "Managed wrapper policy not installed"
    }

    private fun defaultsJson(config: ConfigService): JsonObject {
        val effective = config.getConfig()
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

    private fun previewJson(lineup: DesktopLineup): JsonArray = buildJsonArray {
        gatewayModels.of(lineup).forEach { model ->
            addJsonObject {
                put("id", model.id)
                put("display_name", model.displayName)
                put("description", model.description)
            }
        }
    }

    private fun labelFor(catalog: DoorCatalog, selector: String): String? =
        (catalog.discovered + catalog.discoveredDesktopOnly)
            .firstOrNull { model ->
                model.gatewayId == selector || model.desktopId == selector || model.rows.any { it.model == selector }
            }
            ?.fact
            ?.label
}

private const val POLICY_CURRENT = "current"
private const val POLICY_PARTIAL = "partial"
private const val POLICY_MISSING = "missing"
private const val POLICY_UNREADABLE = "unreadable"
