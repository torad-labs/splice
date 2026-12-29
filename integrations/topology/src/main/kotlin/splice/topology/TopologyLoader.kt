// NEW: load the topology TOML (~/.config/splice/splice.toml, XDG) into the :core schema, with
// jar-bundled defaults materialized on first run (mirrors how ensureMgmtKey lazily writes state).
// ktoml adopted per spike P0-TOML. Loaded ONCE at daemon start — adding a provider/head is an
// operator action that implies a restart (no hot topology). V4-162: the context windows are the
// exception, re-read by TopologyWindows while the daemon runs.
package splice.topology

import com.akuleshov7.ktoml.Toml
import kotlinx.serialization.decodeFromString
import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.config.UserHome
import splice.core.perf.HISTORY_DEFAULT_DAYS
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.TopologyRefusal
import splice.storage.config.ConfigPaths
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** DR-66 redo: the first-run claim as a seam (the DR-67 WrapperClaim precedent) — the
 *  no-concurrent-clobber property (the claim LOSES to a creator that lands between the
 *  proven-absence read and the write, and the winner's bytes are read back) is only testable on
 *  the production path if a test can interleave that creator before the claim. */
internal fun interface StarterWrite {
    fun claim(path: java.nio.file.Path, starter: ByteArray)
}

/** The production claim: CREATE_NEW — exclusive by construction, never a truncate — and owner-only
 *  from creation (V4-275): the operator edits this file by hand, secrets included, and an editor keeps
 *  the mode it finds. */
internal object ExclusiveStarterWrite : StarterWrite {
    override fun claim(path: java.nio.file.Path, starter: ByteArray) {
        SecureFile.createNew0600(path, starter)
    }
}

public object TopologyLoader {

    private const val DEFAULT_TOML = """
[daemon]
control_port = 3096
# Reasoning display (edit + restart; env/PATCH still override):
show_reasoning = "text"
summary = "detailed"
replay_reasoning = true

[defaults]
# How far back splice keeps this install's history: the hourly spend totals and the request
# records, as one window. Days, or "forever". Change it here, or on Settings > Your data in the
# console, where shortening it says how many turns it would delete and deletes nothing until you
# say yes. An install made before this line existed keeps the 90 days it already had.
historyRetentionDays = "$HISTORY_DEFAULT_DAYS"

# No provider is connected on first run. Connect a plan with `splice setup`, or add a
# specific profile with `splice add <profile>`. The ChatGPT, Grok, Kimi and Muse sign-in examples
# are in splice.example.toml.
"""

    /** What a splice.toml that is not there yet starts as, for a caller that must decide before one is written. */
    public fun starter(): Topology = parse(starterText())

    private fun starterText(): String = DEFAULT_TOML.trimIndent() + "\n"

    /** The same file selection that locates the installation's key store. */
    public fun configPath(env: EnvReader = EnvReader(System::getenv)): Path = ConfigPaths().topology(env)

    /** Read-only commands never create a starter or treat an existing broken path as absent. */
    public fun readIfPresent(path: Path): Topology? {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(path)) { "Not a readable configuration file: $path" }
        return read(path)
    }

    /** Preserve the filesystem exception so doctor can distinguish absence from denied access. */
    public fun read(path: Path): Topology = parse(Files.readString(path))

    public fun loadOrMaterialize(path: Path): Topology = loadOrMaterializeWithDigest(path).topology

    /** JW-04: the parsed topology PLUS the sha-256 of the exact bytes it came from. The digest
     *  rides /health so shim/doctor/dashboard can tell "the file changed since boot" — topology
     *  stays deliberately non-hot-reloadable; this only makes the required restart visible. The
     *  one exception is the context windows (V4-162): TopologyWindows re-reads those, and /health
     *  then publishes the version the daemon RUNS, which a window-only edit moves. */
    public data class LoadedTopology(
        val topology: Topology,
        val digest: String,
        /** What boot says and serves past (ConfigRead.Ready.warnings); none outside [loadForBoot]. */
        val warnings: List<TopologyFinding> = emptyList(),
        /** What the file declares, which the writer and the live re-reads compare against; [topology] is what the
         *  daemon runs, without what a check refuses. */
        val declared: Topology = topology,
    )

    public fun loadOrMaterializeWithDigest(path: Path): LoadedTopology =
        loadOrMaterializeWithDigest(path, ExclusiveStarterWrite)

    internal fun loadOrMaterializeWithDigest(path: Path, write: StarterWrite): LoadedTopology {
        val bytes = readOrMaterialize(path, write)
        return LoadedTopology(parse(bytes.toString(Charsets.UTF_8)), sha256Hex(bytes))
    }

    /** A start or a restart: the topology without the parts that cannot serve, each named in [Topology.off], or a
     *  [TopologyRefusal] when the file cannot be read or Splice could not be found under it. The warnings hold what
     *  each local runtime that is up says ([runtimes]) and what is read [beside] the file: each retired knob splice's
     *  environment or saved settings still set. */
    public fun loadForBoot(
        path: Path,
        runtimes: LocalRowFindings = LocalRowFindings { emptyList() },
        beside: BootSettings = BootSettings(),
    ): LoadedTopology {
        return inspect(path, readOrMaterialize(path, ExclusiveStarterWrite), runtimes, beside)
    }

    /** As at boot, but without creating a starter, for doctor, preflight and the desktop harness. */
    public fun inspect(
        path: Path,
        bytes: ByteArray = Files.readAllBytes(path),
        runtimes: LocalRowFindings = LocalRowFindings { emptyList() },
        beside: BootSettings = BootSettings(),
    ): LoadedTopology {
        val dir = path.toAbsolutePath().parent ?: path
        return when (val read = StartConfig(dir, runtimes, beside).read(bytes.toString(Charsets.UTF_8))) {
            is StartRead.Serves -> LoadedTopology(read.topology, sha256Hex(bytes), read.warnings, read.declared)
            is StartRead.Refused -> throw TopologyRefusal(read.findings)
        }
    }

    private fun readOrMaterialize(path: Path, write: StarterWrite): ByteArray {
        // DR-66: the read is the probe. Only proven absence (NoSuch + no NOFOLLOW entry) is a
        // first run; an unreadable existing file — or a dangling dotfiles symlink — aborts loud
        // instead of being clobbered with (or written through by) the starter.
        return Cancellables.runCatchingCancellable { Files.readAllBytes(path) }
            .getOrElse { failure ->
                val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                    !Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                if (!genuinelyAbsent) throw failure
                materializeStarter(path, write)
            }
    }

    /** First-run creation NEVER truncates an unobserved path: the exclusive claim loses to any
     *  concurrent creator, whose file then wins and is read back instead. */
    private fun materializeStarter(path: Path, write: StarterWrite): ByteArray {
        val starter = starterText().toByteArray(Charsets.UTF_8)
        path.parent?.let(Files::createDirectories)
        return Cancellables.runCatchingCancellable {
            write.claim(path, starter)
            starter
        }.getOrElse { failure ->
            if (failure is java.nio.file.FileAlreadyExistsException) Files.readAllBytes(path) else throw failure
        }
    }

    /** Digest of the file as it is on disk RIGHT NOW; null when unreadable (fail open — an
     *  unreadable file must degrade the staleness signal, never break /health or a launch). */
    public fun currentDigest(path: Path): String? {
        if (!Files.exists(path)) return null
        return try {
            sha256Hex(Files.readAllBytes(path))
        } catch (failure: IOException) {
            HandledFailures.record("topology.currentDigest.read", failure)
            null
        }
    }

    /** sha-256 of splice.toml bytes, the one spelling of a topology digest: boot, [currentDigest] and
     *  the live window re-read (V4-162, TopologyWindows) all hash through here. */
    public fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** What [text] declares, whatever part of it the decode refuses left out and named ([Topology.off]); a
     *  [TopologyRefusal] when it cannot be read as a file at all. A value only a check refuses, such as a `ca_file`
     *  that is gone, is declared here: whether it can serve is asked at a start ([loadForBoot]). */
    public fun parse(text: String): Topology {
        val reading = ConfigReading(text)
        return reading.declared() ?: throw TopologyRefusal(reading.findings.distinct())
    }

    /** The decode alone, whose failure is the decoder's own ([ConfigFindings] says what it means). A provider that
     *  lists upstreams in place of a base_url reads its first upstream's as its own from here on. */
    internal fun decode(text: String): Topology = Toml.decodeFromString<Topology>(text).withPoolBases()

    public fun expandHome(raw: String): String =
        UserHome.expand(raw)

    // Version seams so CLI files can drop a splice.core import (median 1.0) without
    // taking the floor. Same pattern as DaemonHealth.cliVersion / ControlPayloads.gatewayVersion.
    public fun gatewayVersion(): String = GATEWAY_VERSION
    public fun shimVersion(): String = SHIM_VERSION
}
