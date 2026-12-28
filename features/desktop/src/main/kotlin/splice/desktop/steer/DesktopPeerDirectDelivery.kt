package splice.desktop.steer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.DesktopProjectDelivery
import splice.sessions.peercontrol.PeerMail
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val JOURNAL_WAIT_ATTEMPTS: Int = 20
private const val JOURNAL_WAIT_STEP_MS: Long = 25L
private const val WAKE_TIMEOUT_SECONDS: Long = 120L
private const val PEER_STEER_DIGEST_CHARS: Int = 32

/** Supplies the currently opened [DesktopSteer] mailbox, or null when Desktop is closed. */
public fun interface ActiveDesktopSteer {
    public operator fun invoke(): DesktopSteer?
}

/** Supplies the active [PeerMail] store, or null when peer messaging is unwired. */
public fun interface ActivePeerMail {
    public operator fun invoke(): PeerMail?
}

/** Runs `splice-cowork wake <peer> --id=<msgId>` for an idle or missed Desktop project chat. */
public fun interface CoworkWakeRunner {
    public suspend fun wake(peer: String, msgId: String): Boolean
}

/** Invokes the local `splice-cowork` executable in the background. */
public class ProcessCoworkWakeRunner(
    private val env: EnvReader,
    private val log: LogSink,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) : CoworkWakeRunner {
    override suspend fun wake(peer: String, msgId: String): Boolean {
        val binary = resolveBinary() ?: return false
        return withContext(io) {
            runWake(binary, peer, msgId)
        }
    }

    private fun runWake(binary: String, peer: String, msgId: String): Boolean = try {
        val process = ProcessBuilder(binary, "wake", peer, "--id=$msgId")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val finished = process.waitFor(WAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            log("[desktop-peer] splice-cowork wake timed out for ${LogSafe.str(peer)}\n")
            false
        } else if (process.exitValue() == 0) {
            true
        } else {
            val detail = output.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty()
            log("[desktop-peer] splice-cowork wake failed for ${LogSafe.str(peer)}: ${LogSafe.str(detail)}\n")
            false
        }
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer_direct.wake_io", failure)
        log("[desktop-peer] splice-cowork wake could not start: ${SafeFailureText.render(failure)}\n")
        false
    }

    private fun resolveBinary(): String? {
        val explicit = env("SPLICE_COWORK_BIN")?.trim()?.takeIf(String::isNotEmpty)
        if (explicit != null && Files.isExecutable(Path.of(explicit))) return explicit
        val localBin = UserHome.dir(env).resolve(".local/bin/splice-cowork")
        if (Files.isExecutable(localBin)) return localBin.toString()
        val pathDirs = env("PATH").orEmpty().split(java.io.File.pathSeparatorChar).filter(String::isNotEmpty)
        for (dir in pathDirs) {
            val candidate = Path.of(dir).resolve("splice-cowork")
            if (Files.isExecutable(candidate)) return candidate.toString()
        }
        return null
    }
}

/**
 * One-step delivery for peer messages sent to Desktop project chats (`dp-...`).
 *
 * When the chat is busy (listening on [DesktopSteer]), delivers directly through `splice-steer` with `asUser = false`
 * and marks the mail read once the mod confirms `entered`. When the chat is idle (`NotActive`) or the mod reports
 * `missed`, runs `splice-cowork wake` in the background and marks the mail read once wake confirms delivery.
 */
public class DesktopPeerDirectDelivery(
    private val steer: ActiveDesktopSteer,
    private val mail: ActivePeerMail,
    private val wake: CoworkWakeRunner,
    private val log: LogSink,
    private val waiter: ProcessWaiter = ProcessWaiter(),
    private val lifecycle: LifecycleScope = LifecycleScope(ProcessDispatchers().io()),
    private val scope: CoroutineScope = lifecycle,
) : DesktopProjectDelivery, AutoCloseable {
    override fun deliver(
        peer: String,
        msgId: String,
        senderName: String,
        text: String,
        receipt: DesktopPeerReceipt?,
    ) {
        if (!peer.startsWith("dp-")) return
        scope.launch {
            Cancellables.runCatchingCancellable {
                deliverNow(peer, msgId, senderName, text, receipt)
            }.onFailure { failure ->
                HandledFailures.record("desktop.peer_direct.deliver", failure)
                log(
                    "[desktop-peer] direct delivery failed for ${LogSafe.str(peer)}: " +
                        "${SafeFailureText.render(failure)}\n",
                )
            }
        }
    }

    private suspend fun deliverNow(
        peer: String,
        msgId: String,
        senderName: String,
        text: String,
        receipt: DesktopPeerReceipt?,
    ) {
        val formatted = "Message from the session $senderName:\n\n$text"
        val steerId = steerIdFor(peer, msgId)
        val activeSteer = steer()
        if (activeSteer == null) {
            triggerWake(peer, msgId, receipt)
            return
        }
        val result = activeSteer.submitPeer(peer, steerId, formatted) { steerReceipt ->
            when (steerReceipt) {
                SteerDelivery.ENTERED -> scope.launch {
                    markRead(peer, msgId)
                    receipt?.send(DeliveryStatus.DELIVERED, null)
                }
                SteerDelivery.MISSED -> scope.launch { triggerWake(peer, msgId, receipt) }
                SteerDelivery.UNKNOWN -> scope.launch {
                    receipt?.send(DeliveryStatus.UNCONFIRMED, "desktop chat stopped before confirming delivery")
                }
                SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> Unit
            }
        }
        if (result is SteerSubmission.NotActive) {
            triggerWake(peer, msgId, receipt)
        }
    }

    private suspend fun triggerWake(peer: String, msgId: String, receipt: DesktopPeerReceipt?) {
        waitForJournal(peer, msgId)
        if (wake.wake(peer, msgId)) {
            markRead(peer, msgId)
            receipt?.send(DeliveryStatus.DELIVERED, null)
        } else {
            receipt?.send(DeliveryStatus.DROPPED, "desktop wake did not deliver the message")
        }
    }

    private suspend fun markRead(peer: String, msgId: String) {
        val peerMail = mail() ?: return
        repeat(JOURNAL_WAIT_ATTEMPTS) {
            if (peerMail.ackMessage(peer, msgId) != null) return
            waiter.wait(JOURNAL_WAIT_STEP_MS)
        }
    }

    private suspend fun waitForJournal(peer: String, msgId: String) {
        val peerMail = mail() ?: return
        repeat(JOURNAL_WAIT_ATTEMPTS) {
            if (peerMail.seqOfMessage(peer, msgId) != null) return
            waiter.wait(JOURNAL_WAIT_STEP_MS)
        }
    }

    private fun steerIdFor(peer: String, msgId: String): String {
        val bytes = "$peer\u0000$msgId".toByteArray(Charsets.UTF_8)
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return "peer-${hex.take(PEER_STEER_DIGEST_CHARS)}"
    }

    override fun close() {
        lifecycle.cancel()
    }
}
