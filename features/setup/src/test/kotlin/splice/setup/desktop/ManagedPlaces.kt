package splice.setup.desktop

import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopPrograms
import java.nio.file.Path

/** Where a test keeps Claude Code's managed settings, Splice's state folder and its launcher: all under [tmp]. Its
 *  installer goes to [sudo] for what it may not write itself, which fails the test unless it expects that. */
abstract class ManagedPlaces(
    val tmp: Path,
    private val sudo: PrivilegeRunner = PrivilegeRunner { error("unexpected sudo call: $it") },
) {
    val home: Path = tmp.resolve("home")
    val state: Path = tmp.resolve("state")
    val platformDir: Path = tmp.resolve("etc/claude-code")
    val managedFile: Path = platformDir.resolve("managed-settings.json")
    val launch: Path = DesktopPrograms(state).launch
    val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }

    fun settings(folder: Path = platformDir): ManagedSettings =
        ManagedSettings("Linux", platformDir = folder, policy = PlatformPolicy("Linux"))

    fun installer(
        directWritable: Boolean,
        runner: PrivilegeRunner = sudo,
        folder: Path = platformDir,
        osName: String = "Linux",
    ): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = env,
        osName = osName,
        managed = settings(folder),
        runner = runner,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { directWritable },
        stateDir = state,
    )
}
