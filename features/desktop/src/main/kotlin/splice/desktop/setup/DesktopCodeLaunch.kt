package splice.desktop.setup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.ManagedSettings
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.topology.desktop.CodeLauncher
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.desktop.harness.DesktopHarnessFile
import splice.desktop.harness.HarnessFileRead
import splice.mcp.harness.McpHarnessDiscovery
import splice.storage.config.StatePaths
import splice.storage.install.SeatdOnMachine
import java.nio.file.Path

/** Only an explicit launcher selection can change the managed default. Both routes keep the gateway and policy. */
public class DesktopCodeLaunch(
    private val env: EnvReader,
    stateDir: Path,
    private val managed: ManagedSettings = ManagedSettings(),
) {
    private val paths = StatePaths(baseOverride = stateDir.toAbsolutePath(), envReader = env)
    private val programs = DesktopPrograms(paths.stateDir, env)

    public val requiresNative: Boolean
        get() = DesktopLaunchToml(env).read()?.config?.codeLauncher == CodeLauncher.NATIVE

    /** The setup wizard and CLI use the same preference and override as profile publication. */
    public fun native(): Boolean {
        val reading = DesktopLaunchToml(env).read() ?: return false
        if (reading.findings.isNotEmpty()) return false
        val desktop = reading.config
        if (desktop.codeConfigDir != null || desktop.seatGroup != null) return false
        return when (desktop.codeLauncher) {
            CodeLauncher.NATIVE -> canChooseLauncher()
            CodeLauncher.MANAGED -> false
            CodeLauncher.AUTO -> preferNative()
        }
    }

    private fun preferNative(): Boolean = bypassDefault() && !needsTranslator() && canChooseLauncher()

    private fun bypassDefault(): Boolean {
        val overrides = DesktopPolicyOverrides(paths.desktopPolicyOverridesFile).values()
        val mode = JsonScalars.str(overrides, PERMISSION_MODE)
            ?: JsonScalars.str(DesktopAppConfig(env).policy(JsonObject(emptyMap())), PERMISSION_MODE)
        return mode == "bypassPermissions"
    }

    /** Only profiles written with our own credential helper belong to us on refresh. */
    public fun applyTo(profile: JsonObject): JsonObject {
        if (JsonScalars.str(profile, HELPER) != programs.credential.toString()) return profile
        return JsonObject(profile + (WRAPPER_ENABLED to JsonPrimitive(!native())))
    }

    private fun needsTranslator(): Boolean {
        val read = DesktopHarnessFile(paths.desktopHarnessesFile).read()
        if (read !is HarnessFileRead.Held || read.ignored.isNotEmpty()) return true
        if (read.choices.values.any { it.enabled && it.harness != McpHarness.CLAUDE.definition }) return true
        if (SeatdOnMachine(env).find() != null) return true
        return McpHarness.AGY in McpHarnessDiscovery(UserHome.dir(env), env).detectedHarnesses()
    }

    private fun canChooseLauncher(): Boolean = managed.permitsNativeLaunch(env, programs.launch)
}

private const val HELPER = "inferenceCredentialHelper"
private const val WRAPPER_ENABLED = "claudeCodeProcessWrapperEnabled"
private const val PERMISSION_MODE = "codeDefaultPermissionMode"
