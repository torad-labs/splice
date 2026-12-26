// NEW: install-target paths (OSS-D R5). install.sh honors SPLICE_BIN_DIR / SPLICE_SHARE_DIR;
// the jar side (`splice install`) must honor the SAME overrides or the two installers disagree
// about where wrappers and the launch shim land (the shim ends up where the jar never looks).
// Lives in core/config beside the layered config it feeds; the reader stays injectable for hermetic
// tests (StatePaths idiom — JVM cannot setenv), since kt-no-system-getenv walls every direct read.
package splice.storage.config

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.install.seatdPipePinDocument
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isSymbolicLink

/** The selected Splice configuration file. Its siblings belong to the same installation. */
public class ConfigPaths {
    /** An empty selector is unset, not the working directory. Keep explicitly relative paths relative. */
    public fun topology(env: EnvReader): Path {
        val override = env("SPLICE_CONFIG")?.takeIf(String::isNotEmpty)
        if (override != null) return Paths.get(UserHome.expand(override, env))
        val xdg = env("XDG_CONFIG_HOME")?.takeIf(String::isNotEmpty)
        val base = if (xdg != null) Paths.get(xdg) else UserHome.dir(env).resolve(".config")
        return base.resolve("splice").resolve("splice.toml")
    }
}

public class InstallPaths(
    binOverride: Path? = null,
    shareOverride: Path? = null,
    envReader: EnvReader = EnvReader(System::getenv),
) {
    public val binDir: Path = binOverride
        ?: envReader("SPLICE_BIN_DIR")?.let { Paths.get(it) }
        ?: UserHome.dir(envReader).resolve(".local/bin")

    /** Only the path and port selectors a launcher needs to recognize this install's daemon. */
    public val launcherProfile: Map<String, String> = buildMap {
        for (name in listOf("SPLICE_CONFIG", "XDG_CONFIG_HOME", "SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT")) {
            envReader(name)?.takeIf(String::isNotEmpty)?.let { put(name, it) }
        }
    }

    public val shareDir: Path = shareOverride
        ?: envReader("SPLICE_SHARE_DIR")?.let { Paths.get(it) }
        ?: UserHome.dir(envReader).resolve(".local/share/splice")

    /** The seatd bundle store shared by the installer and launchers. */
    public val seatdRoot: Path get() = shareDir.resolve("seatd").toAbsolutePath().normalize()

    /** The bundled pin's main multi-call seatd binary path, even before installation. */
    public val seatdBin: Path?
        get() = seatdVersionDir()?.resolve("seatd")

    /** The bundled pin's seatd-pipe symlink path, even before installation; the launchers test it when they run. */
    public val desktopPipe: Path?
        get() = seatdVersionDir()?.resolve("seatd-pipe")

    private fun seatdVersionDir(): Path? = JsonScalars.str(seatdPipePinDocument, "version")
        ?.takeIf(SEATD_VERSION_SEGMENT::matches)
        ?.let(seatdRoot::resolve)
}

// The pin is trusted release data, but a version must still be one path segment.
private val SEATD_VERSION_SEGMENT = Regex("""[0-9]+(?:\.[0-9]+){2}(?:[-+][0-9A-Za-z.+-]+)?""")

/** Ownership is proved by the destination, never just by the command name. */
public object LauncherLinks {
    public fun owns(link: Path, launchShim: Path): Boolean {
        if (!link.isSymbolicLink()) return false
        val target = Cancellables.runCatchingBestEffort { Files.readSymbolicLink(link) }
            .onFailure { HandledFailures.record("launcher_links.read_symlink", it) }
            .getOrNull() ?: return false
        val normalizedShim = launchShim.toAbsolutePath().normalize()
        return when {
            target == launchShim || target == normalizedShim -> true
            !target.isAbsolute -> Cancellables.runCatchingBestEffort { Files.isSameFile(link, launchShim) }
                .onFailure { HandledFailures.record("launcher_links.is_same_file", it) }
                .getOrDefault(false)
            else -> false
        }
    }
}
