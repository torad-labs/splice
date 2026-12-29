// NEW: the install boot canary (`splice check-boot`). Before install.sh replaces a live install it boots the
// candidate jar in a scratch environment: sanitized copy of the person's topology (dialect, models, windows and
// head rules kept; credentials and secrets dropped), free loopback ports, fresh state and config, no live
// daemon state or sockets touched. Exit 0 only after the child's own /health answers ok for its pid and version;
// 3 when the topology itself refuses boot; 1 for any boot or readiness failure.
package splice.app.cli

import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.app.daemon.ConfigPreflight
import splice.core.terminal.TerminalOutput
import splice.core.topology.CanaryTopology
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.topology.TopologyToml
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

private const val CANARY_PREFIX = "splice-canary-"

// why: cap an isolated boot probe at 90 seconds so a hung candidate cannot block install.
private const val CANARY_TIMEOUT_MS = 90_000L

internal class BootCanary(
    private val env: EnvReader,
    private val said: TerminalOutput = TerminalOutput(::println),
    private val archive: BootArchive? =
        env(SPLICE_BOOT_ARCHIVE)?.takeIf(String::isNotBlank)?.let { BootArchive(Path.of(it)) },
    private val child: CanaryChild = SelfCanaryChild(recordsArchive = archive != null),
    private val timeoutMs: Long = CANARY_TIMEOUT_MS,
) {
    private val runner = CanaryRunner(env, said, timeoutMs, archive)

    fun check(): Int {
        val user = ConfigPreflight(env).inspect()
        val refusal = user.refusal
        if (refusal != null) {
            said.line("splice: $refusal")
            return CONFIG_REFUSED_EXIT
        }
        user.sayOff(said)
        return boot(user.topology ?: Topology())
    }

    private fun boot(topology: Topology): Int {
        val ports = CanaryPorts(declaredPorts(topology)).pick(1 + topology.heads.size)
        if (ports == null) {
            said.line("splice: could not allocate free loopback ports for the isolated boot check")
            return 1
        }
        val root = createRoot()
        val scratch = if (root == null) null else prepare(root, ports.first())
        if (scratch == null) return 1
        val headPorts = topology.heads.keys.zip(ports.drop(1)).toMap()
        return try {
            launch(topology, scratch, headPorts)
        } finally {
            deleteRoot(scratch.root)
        }
    }

    private fun prepare(root: Path, port: Int): CanaryScratch? = try {
        CanaryScratch(root, port).also(CanaryScratch::create)
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.scratch", failure)
        deleteRoot(root)
        said.line("splice: could not prepare the isolated boot scratch: ${SafeFailureText.render(failure)}")
        null
    }

    private fun launch(topology: Topology, scratch: CanaryScratch, headPorts: Map<String, Int>): Int {
        val sanitized = CanaryTopology(topology).sanitized(scratch.port, headPorts)
        val wrote = writeConfig(scratch, sanitized)
        val command = if (wrote) child.command(scratch) else null
        if (wrote && command == null) said.line("splice: cannot locate the running jar for the isolated boot check")
        return if (command == null) 1 else runner.run(command, scratch)
    }

    private fun writeConfig(scratch: CanaryScratch, topology: Topology): Boolean = try {
        SecureFile.writeAtomic0600(scratch.config, TopologyToml().render(topology))
        true
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.write_config", failure)
        said.line("splice: could not write the isolated boot config: ${SafeFailureText.render(failure)}")
        false
    }

    private fun createRoot(): Path? = try {
        Files.createTempDirectory(CANARY_PREFIX)
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.scratch", failure)
        said.line(
            "splice: could not create a scratch directory for the isolated boot check: " +
                SafeFailureText.render(failure),
        )
        null
    }

    private fun deleteRoot(root: Path) {
        Cancellables.runCatchingBestEffort {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }.onFailure { HandledFailures.record("cli.boot_canary.cleanup", it) }
    }

    private fun declaredPorts(topology: Topology): Set<Int> = buildSet {
        topology.daemon.controlPort?.let(::add)
        topology.heads.values.forEach { add(it.port) }
        if (topology.share.enabled) add(topology.share.port)
        topology.server.address?.let { add(it.port) }
    }
}
