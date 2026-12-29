package splice.setup.desktop

import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopPrograms
import java.nio.file.Files
import java.nio.file.Path

/** Claude Code's managed settings, Splice's state folder and its launcher on a machine of a test's own, under [tmp]. */
internal class ManagedMachine(tmp: Path) {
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

    fun write(name: String, text: String): Path {
        val file = platformDir.resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }

    /** What the backups beside the managed settings files hold. */
    fun backups(): List<String> = Files.walk(platformDir).use { files ->
        files.filter { ".splice-backup-" in it.fileName.toString() }.map(Files::readString).toList()
    }

    fun settings(folder: Path = platformDir): ManagedSettings =
        ManagedSettings("Linux", platformDir = folder, policy = PlatformPolicy("Linux"))

    fun installer(
        directWritable: Boolean,
        runner: PrivilegeRunner = CommandAfterSudo(),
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

/** Runs what comes after `sudo` as this user, once [meanwhile] has happened: what others do while it asks. */
internal class CommandAfterSudo(private val meanwhile: Runnable = Runnable {}) : PrivilegeRunner {
    override fun invoke(command: List<String>): PrivilegeExit {
        meanwhile.run()
        val process = ProcessBuilder(command.drop(1)).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        return PrivilegeExit(process.waitFor(), said)
    }
}
