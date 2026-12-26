package splice.client.desktop

import splice.core.config.UserHome
import splice.core.install.HostSystem
import splice.core.util.EnvReader
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Electron's Desktop folders. Finding a library does not say who owns its applied configuration. */
public class DesktopProfiles(
    private val env: EnvReader,
    osName: String,
    private val home: Path? = null,
    private val baseDir: Path? = null,
) {
    private val os = HostSystem(osName).os
    private val userHome: Path get() = home ?: UserHome.dir(env)
    public val mac: Boolean = os == HostSystem.Os.MAC || osName.startsWith("Darwin", ignoreCase = true)

    /** The root for local setup, or the explicit root of a Desktop launched beside the default one. */
    public val base: Path
        get() = baseDir ?: if (mac) {
            userHome.resolve("Library/Application Support")
        } else {
            env("XDG_CONFIG_HOME")?.takeIf(String::isNotBlank)?.let(PathProbe::spelled) ?: userHome.resolve(".config")
        }

    public val native: Path get() = base.resolve("Claude")
    public val gateway: Path get() = base.resolve(GATEWAY_FOLDER)
    public val library: Path get() = gateway.resolve(LIBRARY_FOLDER)

    public fun configIn(profile: Path): Path = profile.resolve("claude_desktop_config.json")

    /** MCP can import a Windows configuration without making it a setup or sync target. */
    public fun discoveryFile(): Path {
        if (os != HostSystem.Os.WINDOWS) return configIn(native)
        val roaming = env("APPDATA")?.takeIf(String::isNotBlank)?.let(PathProbe::spelled)
            ?: userHome.resolve("AppData/Roaming")
        return configIn(roaming.resolve("Claude"))
    }

    /** Roots of sibling Desktops with a library, whether or not it applies Splice's configuration. */
    internal fun besideLibraries(): List<Path> {
        val root = base
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { entries ->
            entries.filter { Files.isDirectory(it.resolve(GATEWAY_FOLDER).resolve(LIBRARY_FOLDER)) }
                .sorted()
                .toList()
        }
    }

    /** MCP needs an existing, unlinked profile, not a library. Siblings are ordered by name before [limit] keeps
     *  any, and only eligible ones count toward it. */
    public fun gatewayProfiles(limit: Long): List<Path> {
        val root = base
        val primary = root.resolve(GATEWAY_FOLDER).takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return listOfNotNull(primary)
        val siblings = Files.list(root).use { entries ->
            entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { Files.isDirectory(it.resolve(GATEWAY_FOLDER), LinkOption.NOFOLLOW_LINKS) }
                .sorted()
                .limit(limit)
                .map { it.resolve(GATEWAY_FOLDER) }
                .toList()
        }
        return listOfNotNull(primary) + siblings
    }
}

private const val GATEWAY_FOLDER = "Claude-3p"
private const val LIBRARY_FOLDER = "configLibrary"
