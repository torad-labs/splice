package splice.app.daemon

import kotlinx.serialization.builtins.serializer
import splice.app.Handoff
import splice.app.SocketHandoff
import splice.app.SocketMode
import splice.app.StartState
import splice.core.storage.StateFile
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.server.profile.ServerTlsPreflight
import splice.storage.config.StatePaths
import splice.storage.io.FileStateFile
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.nio.file.Files
import java.nio.file.Path

/**
 * Private status between a Linux socket owner and the JVMs it starts. Only the serving worker records readiness;
 * a candidate that fails its read-only preflight never records a handover request.
 */
internal class ContainerWorker(private val env: EnvReader) {
    private val directory = Path.of(requireNotNull(env(CONTAINER_RUN)) { "socket-worker requires a container owner" })
    private val predecessor = env(SPLICE_SUCCEEDS)?.takeIf(String::isNotBlank)?.let {
        Predecessor(it.toLong(), requireNotNull(env("SPLICE_CONTAINER_PREDECESSOR")?.toLongOrNull()))
    }
    val recovering: Boolean = env("SPLICE_CONTAINER_RECOVERY") == "yes"
    private val ticket = requireNotNull(env("SPLICE_CONTAINER_TICKET")?.toLongOrNull()?.takeIf { it > 0L }) {
        "socket-worker requires a container owner's generation ticket"
    }
    private val parent = ProcessHandle.current().parent().orElseThrow()

    val retirementTarget: Long? get() = predecessor?.pid

    private data class Predecessor(val pid: Long, val ticket: Long)

    init {
        require(directory.isAbsolute && Files.isDirectory(directory)) { "container owner status directory is missing" }
    }

    fun preflight(start: StartState, controlPort: Int): Handoff.Adopted {
        checkState(start.statePaths)
        val topology = start.loaded.topology
        val handoff = SocketHandoff(env).resolve(topology, controlPort, SocketMode.Container)
        if (handoff is Handoff.Refused) {
            val findings = handoff.reasons.joinToString("\n")
            error("container socket activation refused:\n$findings")
        }
        require(handoff is Handoff.Adopted) { "container socket owner must pass named endpoints" }
        topology.server.pem(start.topologyPath.toAbsolutePath().parent)?.let(ServerTlsPreflight::validate)
        return handoff
    }

    private fun checkState(paths: StatePaths) {
        val previous = predecessor ?: return
        require(readiness(previous.ticket).read() == location(paths)) {
            "container worker must keep the owner's state directory"
        }
    }

    fun requestingRetirement() {
        FileStateFile(directory.resolve("$ticket.requested"), Unit.serializer()).write(Unit)
    }

    /** The lock only excludes writers; a crashed predecessor has not completed a live transfer. */
    fun requireTransfer() {
        val previous = predecessor ?: return
        if (Files.isRegularFile(receipt(previous.ticket).path)) return
        check(recovering) { "container handover was not completed by the predecessor" }
        // A last-good restart authorised by the owner is a cold recovery, not a successful live transfer.
        ProcessHandle.of(previous.pid).orElse(null)
            ?.takeIf { it != ProcessHandle.current() && it.parent().orElse(null) == parent }
            ?.onExit()?.get()
    }

    fun transferred() {
        receipt(ticket).write(Unit)
    }

    private fun receipt(generation: Long): StateFile<Unit> =
        FileStateFile(directory.resolve("$generation.transferred"), Unit.serializer())

    private fun readiness(generation: Long): StateFile<String> =
        FileStateFile(directory.resolve("$generation.ready"), String.serializer())

    fun ready(paths: StatePaths, controlPort: Int) {
        val key = Files.readString(paths.mgmtKeyFile).trim()
        val status = ControlPlaneClient.statusOf("http://127.0.0.1:$controlPort/api/server/upstreams", "GET", key)
        check(status == HttpStatus.OK) { "container team listener not ready (control status $status)" }
        check(parent.isAlive && ProcessHandle.current().parent().orElse(null) == parent) {
            "container worker's socket owner exited"
        }
        readiness(ticket).write(location(paths))
        val told = ProcessRunner().spawn(SpawnRequest(listOf("kill", "-USR1", parent.pid().toString()))).waitFor()
        check(told == 0) { "container worker could not tell its socket owner it is ready (kill exited $told)" }
    }

    private fun location(paths: StatePaths): String = paths.stateDir.toAbsolutePath().normalize().toString()
}

internal const val CONTAINER_RUN: String = "SPLICE_CONTAINER_RUN"
internal const val SOCKET_WORKER_COMMAND: String = "socket-worker-v3"
