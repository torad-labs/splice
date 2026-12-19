// NEW: seat name generator and splice.toml launch profile lookup for `splice launch claude`.
package splice.app.cli.launch

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.UUID

internal interface SeatNameGenerator {
    fun generate(workDir: Path): String
}

internal interface LaunchProfileLookup {
    fun knownProfiles(): Set<String>
}

internal class DefaultSeatNameGenerator : SeatNameGenerator {
    override fun generate(workDir: Path): String {
        val raw = workDir.toAbsolutePath().normalize().fileName?.toString().orEmpty()
        val slug = raw.lowercase(Locale.ROOT)
            .replace(NON_SLUG_CHARS, "-")
            .trim('-')
            .take(MAX_SLUG_LENGTH)
            .ifEmpty { DEFAULT_SEAT_PREFIX }
        val suffix = UUID.randomUUID().toString().replace("-", "").take(SEAT_SUFFIX_LENGTH)
        return "$slug-$suffix"
    }
}

internal class TopologyLaunchProfileLookup(
    private val env: EnvReader = EnvReader(System::getenv),
) : LaunchProfileLookup {
    override fun knownProfiles(): Set<String> {
        val path = TopologyLoader.configPath(env)
        if (!Files.exists(path)) return emptySet()
        return Cancellables.runCatchingBestEffort {
            TopologyLoader.parse(Files.readString(path)).launch.profiles.keys
        }.onFailure { HandledFailures.record("cli.launch_catalogs.parse_profiles", it) }.getOrNull().orEmpty()
    }
}

private val NON_SLUG_CHARS = Regex("[^a-z0-9]+")
private const val DEFAULT_SEAT_PREFIX = "claude"

// why: keeps generated seat names concise and readable in `splice session list` and `splice peer list`.
private const val MAX_SLUG_LENGTH = 24

// why: 6 hex chars (16M values) avoids collisions across concurrent seats without noisy names.
private const val SEAT_SUFFIX_LENGTH = 6
