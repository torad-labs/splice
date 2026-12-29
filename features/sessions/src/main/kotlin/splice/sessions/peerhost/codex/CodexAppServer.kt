// NEW: Oct 27, 2026 (docs/peers.md, "A Codex thread as a peer"): a codex peer's connection to the app-server that runs
// its thread. The app-server is the one listening on the Codex home's control socket,
// app-server-control/app-server-control.sock, or else the daemon its app-server-daemon/daemon.pid names, found as the
// MCP config finds it. The helper connects, initializes, and reads the thread without its turns: a thread that home's
// app-server has not loaded has no peer. It never starts or resumes a thread.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.GATEWAY_VERSION
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.mcp.harness.NativeCodexDaemonSocketDiscovery
import splice.mcp.harness.NativeCodexSocketPath
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.TurnStart
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

// why: a thread read, an initialize or a history read answers in well under a second; 15 s is the MCP config dialog's.
private const val READ_TIMEOUT_MS = 15_000L

// why: turn/start answers once the turn is made, before the model runs; a minute covers a loaded app-server.
private const val TURN_TIMEOUT_MS = 60_000L

// why: opening a WebSocket on a local socket answers at once; 5 s is the desktop connection's.
private const val WEBSOCKET_OPEN_TIMEOUT_MS = 5_000L

/** The thread status of a thread its app-server has not loaded, or has unloaded. */
internal const val NOT_LOADED: String = "notLoaded"
private const val USER_MESSAGE = "userMessage"
private const val TYPE = "type"

/** Where a Codex home's app-server listens. */
internal class CodexEndpoints {
    private val sockets = NativeCodexSocketPath()
    private val daemons = NativeCodexDaemonSocketDiscovery()

    /** The socket the control socket leads to, else the daemon's listener; null when no app-server runs there. The
     *  socket the link leads to, not the link: a Unix socket path holds 108 bytes, and a deep Codex home puts its link
     *  past them while the socket itself sits in a short folder (Oct 28: "Unix domain path too long"). */
    public fun find(home: Path): Path? {
        val control = home.resolve("app-server-control").resolve("app-server-control.sock")
        val resolved = if (Files.exists(control)) {
            try {
                control.toRealPath()
            } catch (failure: IOException) {
                HandledFailures.record("peer.codex.resolve_control_socket", failure)
                null
            }
        } else {
            null
        }
        return if (resolved != null && sockets.present(resolved)) resolved else daemons.find(home)?.path
    }
}

/** How opening the thread went. */
internal sealed class CodexOpen {
    /** A WebSocket to the app-server is open; [CodexAppThread.greet] says whether it has the thread. */
    data class Open(public val thread: CodexLiveThread) : CodexOpen()

    data class Gone(public val reason: String) : CodexOpen()
}

/** Reaches an existing desktop owner first, then the home's shared app-server. Never loads or resumes a thread. */
internal class CodexAppServers(private val io: CoroutineDispatcher) {
    private val endpoints = CodexEndpoints()

    /** Connects to [binding]'s app-server and reads its thread. The caller runs [CodexAppThread.read] alongside. */
    public suspend fun open(
        binding: CodexBinding,
    ): CodexOpen = CodexDesktopServers(io).open(binding) ?: openShared(binding)

    private suspend fun openShared(binding: CodexBinding): CodexOpen {
        val path = endpoints.find(Path.of(binding.home))
            ?: return CodexOpen.Gone("no Codex app-server listens for ${binding.home}")
        val socket = try {
            connect(path)
        } catch (failure: IOException) {
            return CodexOpen.Gone("the app-server at $path could not be reached: ${SafeFailureText.render(failure)}")
        }
        return if (socket == null) {
            CodexOpen.Gone("the app-server at $path did not open a WebSocket")
        } else {
            CodexOpen.Open(CodexAppThread(CodexRpc(socket, io), binding.thread))
        }
    }

    /** Null when the existing owner is reachable, else why no message could reach the thread. The attach checks the
     *  same connector as the helper before registering anything, so a shared daemon's unloaded copy cannot stand in
     *  for a live desktop chat. This dialog starts or resumes nothing. */
    public suspend fun unreachable(binding: CodexBinding): String? = when (val opened = open(binding)) {
        is CodexOpen.Gone -> opened.reason
        is CodexOpen.Open -> coroutineScope {
            val thread = opened.thread
            val reading = async { thread.read() }
            val greeting = thread.greet()
            thread.close()
            reading.await()
            (greeting as? CodexGreeting.Refused)?.reason
        }
    }

    /** The open WebSocket; null when the app-server did not open one, or not within [WEBSOCKET_OPEN_TIMEOUT_MS]. */
    private suspend fun connect(path: Path): CodexSocket? {
        var channel: SocketChannel? = null
        var connected: CodexSocket? = null
        try {
            connected = withTimeoutOrNull(WEBSOCKET_OPEN_TIMEOUT_MS) {
                try {
                    runInterruptible(io) {
                        val opened = SocketChannel.open(StandardProtocolFamily.UNIX)
                        channel = opened
                        opened.connect(UnixDomainSocketAddress.of(path))
                        CodexSocket(opened).takeIf { it.handshake() }
                    }
                } catch (interrupted: ClosedByInterruptException) {
                    // The deadline ends a waiting socket call this way: no answer in time, not a failed connection.
                    HandledFailures.record("peer.codex.open_interrupted", interrupted)
                    null
                }
            }
            return connected
        } finally {
            if (connected == null) channel?.close()
        }
    }
}

/** The thread on its app-server, as the delivery and the helper's watch use it. */
internal class CodexAppThread(private val rpc: CodexRpc, private val thread: String) : CodexLiveThread {
    override val notifications: ReceiveChannel<CodexEvent> get() = rpc.notifications

    /** Reads every message until the connection ends; why it ended. Runs alongside everything else. */
    override suspend fun read(): String = rpc.read()

    /** Initializes the dialog and reads the thread: its status type, or why it cannot be a peer. */
    override suspend fun greet(): CodexGreeting {
        val init = rpc.request(
            "initialize",
            buildJsonObject {
                putJsonObject("clientInfo") {
                    put("name", "splice_peer")
                    put("title", "Splice codex peer")
                    put("version", GATEWAY_VERSION)
                }
                putJsonObject("capabilities") { put("experimentalApi", true) }
            },
            READ_TIMEOUT_MS,
        )
        if (init !is CodexAnswer.Result) return CodexGreeting.Refused("initialize: ${reason(init)}")
        rpc.notify("initialized")?.let { return CodexGreeting.Refused(it) }
        val read = rpc.request("thread/read", threadParams(includeTurns = false), READ_TIMEOUT_MS)
        val status = (read as? CodexAnswer.Result)?.let { statusOf(it.value as? JsonObject) }
        return when {
            read !is CodexAnswer.Result -> CodexGreeting.Refused("thread/read: ${reason(read)}")
            status == null -> CodexGreeting.Refused("thread/read answered no thread status")
            status == NOT_LOADED -> CodexGreeting.Refused("the app-server has not loaded the thread")
            else -> CodexGreeting.Loaded(status)
        }
    }

    override suspend fun startTurn(clientId: String, text: String): TurnStart {
        val params = buildJsonObject {
            put(CODEX_THREAD_ID_FIELD, thread)
            put("clientUserMessageId", clientId)
            putJsonArray("input") {
                add(
                    buildJsonObject {
                        put(TYPE, "text")
                        put("text", text)
                        put("text_elements", buildJsonArray { })
                    },
                )
            }
        }
        return when (val answer = rpc.request("turn/start", params, TURN_TIMEOUT_MS)) {
            is CodexAnswer.Result -> {
                val turn = (answer.value as? JsonObject)?.get("turn") as? JsonObject
                JsonScalars.str(turn, "id")?.let { TurnStart.Started(it) }
                    ?: TurnStart.Unknown("Codex answered turn/start without a turn id")
            }
            is CodexAnswer.Error -> TurnStart.Refused(answer.message)
            is CodexAnswer.Lost ->
                if (answer.sent) TurnStart.Unknown(answer.reason) else TurnStart.NotSent(answer.reason)
        }
    }

    override suspend fun holds(clientId: String): Boolean? {
        val answer = rpc.request("thread/read", threadParams(includeTurns = true), READ_TIMEOUT_MS)
        val turns = ((answer as? CodexAnswer.Result)?.value as? JsonObject)
            ?.let { it["thread"] as? JsonObject }?.get("turns") as? JsonArray ?: return null
        return turns.any { turn ->
            ((turn as? JsonObject)?.get("items") as? JsonArray).orEmpty().any { item ->
                val entry = item as? JsonObject
                JsonScalars.str(entry, TYPE) == USER_MESSAGE && JsonScalars.str(entry, "clientId") == clientId
            }
        }
    }

    override fun close() {
        rpc.close()
    }

    /** Whether [params] is about this thread. */
    override fun mine(params: JsonObject?): Boolean = JsonScalars.str(params, CODEX_THREAD_ID_FIELD) == thread

    private fun threadParams(includeTurns: Boolean): JsonObject = buildJsonObject {
        put(CODEX_THREAD_ID_FIELD, thread)
        put("includeTurns", includeTurns)
    }

    private fun statusOf(result: JsonObject?): String? =
        ((result?.get("thread") as? JsonObject)?.get("status") as? JsonObject)?.let { JsonScalars.str(it, TYPE) }

    private fun reason(answer: CodexAnswer): String = when (answer) {
        is CodexAnswer.Result -> "an unexpected answer"
        is CodexAnswer.Error -> answer.message
        is CodexAnswer.Lost -> answer.reason
    }
}

/** How the greeting went: the thread is loaded with a status, or why it is no peer. */
internal sealed class CodexGreeting {
    data class Loaded(public val status: String) : CodexGreeting()

    data class Refused(public val reason: String) : CodexGreeting()
}
