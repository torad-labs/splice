package splice.storage.process

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.ProcessEnv
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Moves an agent the gateway started, and with it every program the agent runs, out of the gateway's own cgroup.
 *
 * A child of a systemd service stays in the service's cgroup, and so do its children. On Dec 26, 2026 a chat's `agy` ran
 * `cargo nextest` inside splice.service, where the build and the gateway shared one CPU quota. A build that used it up
 * paused the gateway too, and every session's model stream goes through the gateway. The gateway keeps its share to itself
 * now. An agent gets a quota of the size the service has, and none where the service has none.
 *
 * The agent is started as always and moved once it runs. A move that fails leaves it where it was.
 */
public class AgentScope(
    private val log: LogSink,
    private val env: EnvReader = ProcessEnv,
    private val proc: LinuxProc = LinuxProc(),
    private val cgroups: Path = Path.of("/sys/fs/cgroup"),
) {
    /** Moves [agent] into a scope of its own; false where it stays: off Linux, outside a user service, or on a refusal. */
    public fun adopt(agent: Process): Boolean = Cancellables.runCatchingBestEffort {
        move(agent)
    }.onFailure { HandledFailures.record("agent_scope.move", it) }.getOrDefault(false)

    private fun move(agent: Process): Boolean {
        val own = cgroup() ?: return false
        val service = own.fileName?.toString()?.takeIf {
            it.endsWith(SERVICE_UNIT_SUFFIX) && USER_MANAGER_CGROUP in own.toString()
        }
        val busctl = service?.let { ExecutablePath().find("busctl", env) } ?: return false
        val moved = ProcessRunner().run(
            ProcessRequest(
                command = listOf(busctl.toString()) + CALL + unit(agent, service, quota(own)),
                timeoutMs = MOVE_TIMEOUT_MS,
                userManagerBus = true,
            ),
        )
        val done = moved is ProcessOutcome.Exited && moved.code == 0
        if (!done) log("[agent-scope] process ${agent.pid()} stays in $service: systemd did not move it\n")
        return done
    }

    /** StartTransientUnit's arguments. PartOf stops the agent with the service, as the shared cgroup did. */
    private fun unit(agent: Process, service: String, quota: Long?): List<String> {
        val pids = listOf(agent.pid()) + agent.descendants().map(ProcessHandle::pid).toList()
        val limits = quota?.let { listOf("CPUQuotaPerSecUSec", "t", it.toString()) }.orEmpty()
        val count = if (quota == null) UNLIMITED_PROPERTIES else UNLIMITED_PROPERTIES + 1
        return listOf("splice-agent-${agent.pid()}-${System.nanoTime()}.scope", "fail", count.toString()) +
            listOf("PIDs", "au", pids.size.toString()) + pids.map(Long::toString) +
            listOf("Slice", "s", AGENTS_SLICE) +
            listOf("PartOf", "as", "1", service) +
            listOf("CollectMode", "s", "inactive-or-failed") +
            limits +
            "0"
    }

    /** This process's own cgroup, null where there is no cgroup v2 to read. */
    private fun cgroup(): Path? = try {
        Files.readAllLines(proc.self.resolve("cgroup"))
            .firstOrNull { it.startsWith(CGROUP_V2_ENTRY) }
            ?.let { Path.of(it.removePrefix(CGROUP_V2_ENTRY)) }
    } catch (failure: IOException) {
        HandledFailures.record("agent_scope.cgroup", failure)
        null
    }

    /** CPU microseconds per second that [own] may use, null without a quota. `cpu.max` holds "<quota|max> <period>". */
    private fun quota(own: Path): Long? = try {
        val fields = Files.readString(cgroups.resolve(own.toString().removePrefix("/")).resolve("cpu.max"))
            .trim().split(' ')
        if (fields.first() == "max") {
            null
        } else {
            val period = fields[1].toLong()
            require(period > 0L)
            Math.multiplyExact(fields.first().toLong(), MICROS_PER_SECOND) / period
        }
    } catch (failure: IOException) {
        HandledFailures.record("agent_scope.quota", failure)
        null
    }
}

/** Where agents run: one place to see them all, and to give them a limit of their own. */
private const val AGENTS_SLICE = "app-splice-agents.slice"

private const val SERVICE_UNIT_SUFFIX = ".service"
private const val USER_MANAGER_CGROUP = "/user@"
private const val CGROUP_V2_ENTRY = "0::"
private const val MICROS_PER_SECOND = 1_000_000L

// PIDs, Slice, PartOf and CollectMode; a quota is the fifth.
private const val UNLIMITED_PROPERTIES = 4

// why: the move takes a few milliseconds. A user manager that does not answer must not hold up the chat.
private const val MOVE_TIMEOUT_MS = 2_000L

private val CALL = listOf(
    "--user",
    "call",
    "org.freedesktop.systemd1",
    "/org/freedesktop/systemd1",
    "org.freedesktop.systemd1.Manager",
    "StartTransientUnit",
    "ssa(sv)a(sa(sv))",
)
