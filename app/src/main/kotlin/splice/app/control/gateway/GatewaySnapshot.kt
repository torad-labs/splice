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
import splice.app.cli.session.DefaultSeatdLocator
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
import splice.core.config.InstallPaths
import splice.core.config.Knob
import splice.core.config.KnobWords
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SEATD_PIPE_BINARY
import splice.lifecycle.seatd.SeatdInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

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
        val seatd = resolveSeatd(env)
        val launch = DesktopPrograms(daemon.statePaths.stateDir, env).launch
        val wrapper = WrapperSettings(managedSettings.reading(env), launch)
        val (policyStatus, policyDetail) = managedPolicySummary(wrapper)
        return buildJsonObject {
            put("enabled", mode == DesktopMode.APP || mode == DesktopMode.STANDARD || mode == DesktopMode.SIDE_BY_SIDE)
            put("mode", mode.wire)
            put("mode_said", mode.said(other))
            put("starting_model", startingId)
            put("starting_model_selector", startingSelector)
            put("starting_model_label", startingLabel)
            put("seatd_installed", seatd.installed)
            put("seatd_version", seatd.version)
            put("seatd_source", seatd.source)
            put("seatd_path", seatd.path)
            put("managed_policy_status", policyStatus)
            put("managed_policy_detail", policyDetail)
            put("restart_pending", daemon.restartPending())
        }
    }

    internal fun resolveSeatd(env: EnvReader): SeatdPresence {
        SeatdInstaller(env).installed()?.let { loc ->
            return SeatdPresence(
                installed = true,
                version = loc.version,
                source = SEATD_BUNDLED,
                path = loc.path.toString(),
            )
        }
        val paths = InstallPaths(envReader = env)
        val found = DefaultSeatdLocator(env).find() ?: findPipeOnPath(env, paths)
        if (found == null) {
            return SeatdPresence(installed = false, version = null, source = SEATD_MISSING, path = null)
        }
        val root = paths.seatdRoot.toAbsolutePath().normalize()
        val normalized = found.toAbsolutePath().normalize()
        val managed = normalized.startsWith(root)
        val version = if (managed) {
            val rel = root.relativize(normalized)
            rel.takeIf { it.nameCount >= 2 }?.getName(0)?.toString()
        } else {
            null
        }
        val source = if (managed) SEATD_MANAGED else SEATD_SYSTEM
        return SeatdPresence(installed = true, version = version, source = source, path = found.toString())
    }

    private fun findPipeOnPath(env: EnvReader, paths: InstallPaths): Path? {
        val pathDirs = env("PATH")?.split(File.pathSeparator)?.filter(String::isNotBlank)?.map(Path::of).orEmpty()
        return (pathDirs + paths.binDir)
            .map { it.resolve(SEATD_PIPE_BINARY) }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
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
