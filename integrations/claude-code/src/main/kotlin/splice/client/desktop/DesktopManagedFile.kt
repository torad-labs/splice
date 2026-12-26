// What Claude Desktop 20.3155.1 makes of a managed configuration (read from its bundle on Dec 26, 2026). It goes on
// reading the local library beside `/etc/claude-desktop/managed-settings.json` only while every key there is one its
// settings schema marks as leaving user-level settings on (`deactivatesUserLevelSettings` other than "all"): such a
// file turns on a feature, as `claudeCodeProcessWrapperEnabled` does, and names no provider. Any other key, the
// provider's among them, leaves the library unread. So does a file it can't use: not root's alone, no JSON object,
// or an empty one. macOS's managed preferences are not opened: that one exists is enough.
package splice.client.desktop

import kotlinx.serialization.json.Json
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.name

public class DesktopManagedFile(
    /** The file Desktop uses only while root alone can write it and its folder; a test names its own. */
    private val system: Path = Path.of(DESKTOP_MANAGED_FILE),
) {
    /** Why Claude Desktop reads no local configuration while [file], which exists, is there; null when it still does. */
    public fun shadows(file: Path): String? = when {
        file.name.endsWith(PLIST_SUFFIX) -> "exists"
        !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) -> "is not a regular file"
        file == system && !(rootsAlone(file) && rootsAlone(file.parent)) ->
            "is not used: it and its folder must be owned by root and not group- or world-writable"
        else -> settings(file)
    }

    private fun settings(file: Path): String? {
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            return "can't be read (${SafeFailureText.render(failure)})"
        }
        val json = JsonScalars.strictObjectOrNull(Json, text.removePrefix(BYTE_ORDER_MARK), lastKeyWins = true)
        return when {
            json == null -> "is not a JSON object"
            json.isEmpty() -> "is an empty object, which Claude Desktop can't use"
            else -> (json.keys - KEEPS_USER_SETTINGS).takeIf { it.isNotEmpty() }?.let { "sets ${it.joinToString()}" }
        }
    }

    private fun rootsAlone(path: Path): Boolean =
        Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name == ROOT_USER &&
            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).none { it in WRITES_BY_OTHERS }
}

private const val PLIST_SUFFIX = ".plist"
private const val BYTE_ORDER_MARK = "\uFEFF"

private const val ROOT_USER = "root"
private val WRITES_BY_OTHERS = setOf(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)

// Every key of Desktop 20.3155.1 that leaves the local library in use, each renamed one under both its names.
private val KEEPS_USER_SETTINGS = setOf(
    "ExtensionSettings",
    "NativeMessagingAllowlist",
    "NativeMessagingBlocklist",
    "NativeMessagingUserLevelHosts",
    "allowStandardUserUpdates",
    "autoUpdaterEnforcementHours",
    "autoUpdaterIdleRestartHours",
    "builtinBrowserClientCertificateHosts",
    "claudeCodeProcessWrapperEnabled",
    "computerUseEnabled",
    "configRecheckIntervalMinutes",
    "coworkEDRIntegration",
    "coworkEDRIntegrationConfig",
    "coworkEDRIntegrationVendor",
    "coworkFileCheckExportEnabled",
    "coworkFileReadCheck",
    "dangerousMaxVersion",
    "deploymentLogo",
    "disableAutoUpdates",
    "disableConfigDeprecationWarnings",
    "disableConnectorSignInInApp",
    "disableWslSessions",
    "egressProxyPacUrl",
    "egressProxyUrl",
    "fileReadCheck",
    "fileReadCheckExportEnabled",
    "installedUpdateEnforcementEnabled",
    "installedUpdateEnforcementHours",
    "isArtifactAppFullAccessEnabled",
    "isArtifactAppPermissionsEnabled",
    "isArtifactAppsEnabled",
    "organizationAnnouncement",
    "overrideClaudeCodeSettings",
    "quickWriteEnabled",
    "relaunchEnforcementHours",
    "releaseChannel",
    "relocateUncUserData",
    "remoteComponentsBaseUrl",
    "remoteFileDownloads",
    "screenRecordingEnabled",
    "screenThemesEnabled",
    "sshHostProgramsPreinstalled",
    "updateViaUpdatesHost",
    "windowTitleNamesEnabled",
    "workspaceVmEdrPackagePath",
    "workspaceVmEdrSensorConfig",
    "workspaceVmEdrVendorId",
)
