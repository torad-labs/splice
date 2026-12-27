package splice.desktop.acp

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.desktop.pipe.PipeLeg
import splice.sessions.note.PeerNoteSocket
import splice.sessions.note.PeerWire
import splice.sessions.peer.store.InboundFrame
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.io.JSONL_LOCK_SUFFIX
import splice.storage.io.JsonlSink
import splice.storage.io.SecureFile
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

private const val TRANSFER_ID = "SPLICE_ACP_PEER_TRANSFER"

// why: registrations appear after initialize, normally within a second. Avoid spinning during a slow open.
private const val REGISTRATION_MS = 250L

/** One wrapper-owned handover per ACP child. No peer key, auth frame or program output crosses this boundary.
 * Only the verified native successor receives these envelopes on its own peer socket. */
public class PeerTransfer(
    private val sessions: Path,
    private val waiter: Waiter = ProcessWaiter(),
) {
    private val id = UUID.randomUUID().toString()
    private val transfer = TransferFiles(sessions)
    private val file = transfer.path(id)

    public fun configure(environment: MutableMap<String, String>, agy: Boolean) {
        if (agy) environment[TRANSFER_ID] = id else environment.remove(TRANSFER_ID)
    }

    public suspend fun submit(leg: PipeLeg, session: String, io: CoroutineDispatcher, err: TerminalOutput) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return
        try {
            val target = registered(leg, session)
            if (target == null) {
                err.line("The next program ended before opening its peer inbox. Pending messages remain in $file")
                return
            }
            forward(target, io, err)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.peer.transfer", failure)
            err.line("Peer handover was interrupted. Check receipts before recovering messages from $file")
        }
    }

    private suspend fun registered(leg: PipeLeg, session: String): SessionRecord? {
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        while (leg.alive) {
            val target = registry.read().singleOrNull {
                it.sessionId == session && it.availability == SessionAvailability.LIVE &&
                    it.process.messagingSocketPath != null && leg.owns(it.process.pid)
            }
            if (target != null) return target
            waiter.wait(REGISTRATION_MS)
        }
        return null
    }

    private suspend fun forward(target: SessionRecord, io: CoroutineDispatcher, err: TerminalOutput) {
        val socket = PeerNoteSocket(io, registryDirs = listOf(sessions))
        val seen = mutableSetOf<Triple<String?, String?, String>>()
        var unsettled = false
        for (line in Files.readAllLines(file)) {
            val frame = PeerWire.decode(line) as? InboundFrame.Message
            val id = frame?.msgId
            if (frame == null || id == null) {
                unsettled = true
            } else if (frame.sessionId != target.sessionId) {
                unsettled = true
            } else if (seen.add(Triple(frame.claimedAddress, frame.claimedName, id))) {
                val outcome = socket.send(target, frame.text, transfer.sender(frame), id)
                if (outcome !is SendOutcome.Submitted) unsettled = true
            }
        }
        if (unsettled) {
            err.line("Some peer sends are unconfirmed. Check receipts before recovering messages from $file")
        } else {
            Files.deleteIfExists(file)
            Files.deleteIfExists(file.resolveSibling("${file.fileName}$JSONL_LOCK_SUFFIX"))
        }
    }
}

private val TRANSFER_NAME = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

internal class TransferFiles(private val sessions: Path) {
    fun path(id: String): Path = sessions.resolve(".acp-$id.pending")

    /** The old owner writes only during switch. Its parent waits for exit before reading. */
    fun writer(env: EnvReader, session: String, log: LogSink): TransferWriter? {
        val id = env(TRANSFER_ID)?.takeIf { TRANSFER_NAME.matches(it) } ?: return null
        return TransferWriter(path(id), session, log, this)
    }

    fun sender(frame: InboundFrame.Message): PeerSender {
        val from = frame.claimedAddress?.removePrefix("uds:")
        val reply = frame.replyAddress?.removePrefix("uds:") ?: from
        return PeerSender(from.orEmpty(), frame.claimedName ?: "peer", reply.orEmpty(), inbox = from != null)
    }
}

internal class TransferWriter(
    private val file: Path,
    private val session: String,
    private val log: LogSink,
    private val transfer: TransferFiles,
) {
    private var opened = false

    @Synchronized
    fun append(frame: InboundFrame.Message): Boolean = try {
        if (!opened) {
            SecureFile.createNew0600(file, byteArrayOf())
            opened = true
        }
        val id = frame.msgId ?: UUID.randomUUID().toString()
        val line = PeerWire.encodeMessage(id, session, frame.text, transfer.sender(frame))
        JsonlSink.appendLine(file, line.removeSuffix("\n"), maxBytes = Long.MAX_VALUE)
        true
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer.keep_waiting", failure, log)
        false
    }
}
