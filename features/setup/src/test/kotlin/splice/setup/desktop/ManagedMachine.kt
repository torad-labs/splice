package splice.setup.desktop

import java.nio.file.Files
import java.nio.file.Path

/** A machine whose sudo runs the installer's commands for real, under [tmp]. */
internal class ManagedMachine(tmp: Path) : ManagedPlaces(tmp, CommandAfterSudo()) {
    fun write(name: String, text: String): Path {
        val file = platformDir.resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }

    /** What the backups beside the managed settings files hold. */
    fun backups(): List<String> = Files.walk(platformDir).use { files ->
        files.filter { ".splice-backup-" in it.fileName.toString() }.map(Files::readString).toList()
    }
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
