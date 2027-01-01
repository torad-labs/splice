// NEW: desktop-antigravity (door chat). Loopback HTTP MCP server exposing a Claude Desktop Chat
// turn's Anthropic `tools` to a pooled `agy acp` session. When agy invokes a bridged tool via
// `tools/call`, the HTTP handler suspends on a CompletableFuture and emits the call to the active
// HTTP turn so Splice ends the turn with `tool_use`. When Desktop Chat follows up with
// `tool_result`, `supplyResults` completes the future and agy seamlessly continues.
package splice.provider.antigravity.door

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.provider.antigravity.MCP_WIRE_PREFIX
import splice.provider.antigravity.McpBridgeWire
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One Anthropic custom tool definition exposed to agy as an MCP tool. */
internal data class AnthropicToolDef(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val local: Boolean = false,
) {
    /** Descriptions are live documentation. A different executor or input schema changes the tool itself. */
    fun contract(): AnthropicToolDef = copy(description = "")
}

/** Schema keys are ordered by the request parser. Native resume needs the documentation too,
 * while warm reuse and effect receipts compare only names, schemas and executors. */
internal class DoorToolSurface(tools: List<AnthropicToolDef>) {
    val documented = tools.sortedBy { it.name }

    fun contracts(): List<AnthropicToolDef> = documented.map(AnthropicToolDef::contract)
}

/** One tool call agy invoked on our loopback MCP server, paused waiting for Desktop Chat's result. */
internal data class BridgedToolCall(
    val id: String,
    val name: String,
    val input: JsonObject,
    val contextConfirmed: Boolean = true,
)

/** One tool result Desktop Chat returned in its follow-up `/v1/messages` request, its [content] as MCP items. */
internal data class BridgedToolResult(
    val toolUseId: String,
    val content: List<JsonObject>,
    val isError: Boolean,
)

/** Prompt-owned delivery queue for bridged MCP tool calls emitted across pause/resume HTTP turns. */
internal class PromptMailbox {
    private val channel = Channel<BridgedToolCall>(Channel.UNLIMITED)

    // Guarded by PromptRegistry.stateLock.
    var open: Boolean = true
    var detached = false
    val answered = mutableSetOf<String>()
    val desktop = mutableSetOf<String>()

    // Only the ACP reader exposes calls. After interruption this batch is immutable.
    val exposed = mutableSetOf<String>()
    val callbacks = mutableSetOf<String>()

    val calls: ReceiveChannel<BridgedToolCall> get() = channel

    fun tryEnqueue(call: BridgedToolCall): Boolean = channel.trySend(call).isSuccess

    fun closeChannel() {
        open = false
        desktop.clear()
        channel.close()
    }
}

internal fun interface AbandonedPrompt {
    fun retire(mailbox: PromptMailbox)
}

/** Virtual loopback HTTP MCP server for one pooled Desktop Chat `agy acp` session. */
internal class DoorToolBridge(
    private val waitMs: Long = TimeUnit.SECONDS.toMillis(TOOL_WAIT_SECONDS),
    private val abandoned: AbandonedPrompt = AbandonedPrompt { },
) : AutoCloseable {
    private val tokenHex: String = ByteArray(DOOR_BRIDGE_TOKEN_BYTES)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val wire = McpBridgeWire(
        "Bearer $tokenHex".toByteArray(StandardCharsets.UTF_8),
        setOf(CHAT_MCP_SERVER, DOOR_HOOK_SERVER),
    )
    private val toolsRef = AtomicReference<List<AnthropicToolDef>>(emptyList())
    val systemHook = DoorSystemHook()
    private val registry = PromptRegistry(systemHook)
    private val executor = Executors.newCachedThreadPool { task ->
        Executors.defaultThreadFactory().newThread(task).apply {
            name = "splice-agy-door-mcp"
            isDaemon = true
        }
    }
    private val exchanges = AtomicInteger()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext(MCP_WIRE_PREFIX, ::handle)
        executor = this@DoorToolBridge.executor
        start()
    }

    val port: Int get() = server.address.port

    fun setTools(tools: List<AnthropicToolDef>) {
        toolsRef.set(tools)
    }

    val contextReady: Boolean get() = registry.contextReady
    val pendingContext: Deferred<Unit>? get() = registry.pendingContext

    fun installHook(folder: Path) {
        systemHook.install(folder, port, tokenHex)
    }

    fun armOpeningContext(system: String?, history: String? = null, defer: Boolean = false) {
        registry.armContext(system, history, defer)
    }

    /** Exact tool names currently registered on this virtual loopback bridge for the active session. */
    fun registeredToolNames(): Set<String> = toolsRef.get().mapTo(HashSet()) { it.name }

    /** True only when [name] is an exact tool registered on this virtual loopback bridge for the active session. */
    fun hasRegisteredTool(name: String): Boolean = name.isNotEmpty() && toolsRef.get().any { it.name == name }

    /** Opens a new prompt-owned mailbox atomically, closing any previous prompt and cancelling its pending calls. */
    fun openPrompt(): PromptMailbox? = registry.openPrompt()

    fun interrupt(mailbox: PromptMailbox): Boolean = registry.interrupt(mailbox)

    /** Ends [mailbox] atomically, closing its channel and failing any pending calls owned by it. */
    fun endPrompt(mailbox: PromptMailbox, reason: String) = registry.endPrompt(mailbox, reason)

    fun offerToDesktop(mailbox: PromptMailbox, id: String): Boolean = registry.offerToDesktop(mailbox, id)

    fun outstanding(mailbox: PromptMailbox): List<String> = registry.outstanding(mailbox)

    fun onlyReads(mailbox: PromptMailbox, ids: Set<String>): Boolean = registry.onlyReads(mailbox, ids)

    fun matchesAll(mailbox: PromptMailbox, results: List<BridgedToolResult>): Boolean =
        registry.matchesAll(mailbox, results)

    fun isCallPending(mailbox: PromptMailbox, callId: String): Boolean =
        registry.isCallPending(mailbox, callId)

    fun deliverResults(
        mailbox: PromptMailbox,
        ask: DoorAgyAsk,
        journal: DoorToolJournal,
        updateContext: Runnable = Runnable {},
    ): Boolean = registry.deliverResults(mailbox, ask, journal, updateContext)

    fun supplyResults(mailbox: PromptMailbox, results: List<BridgedToolResult>): Int =
        registry.supplyResults(mailbox, results)

    /** ACP `mcpServers` entry pointing agy at this loopback virtual server. */
    fun acpServerSpec(): JsonObject = buildJsonObject {
        put("name", CHAT_MCP_SERVER)
        put("type", "http")
        put("url", "http://127.0.0.1:$port$MCP_WIRE_PREFIX$CHAT_MCP_SERVER")
        putJsonArray("headers") {
            add(
                buildJsonObject {
                    put("name", "Authorization")
                    put("value", "Bearer $tokenHex")
                },
            )
        }
    }

    override fun close() {
        if (!registry.close()) return
        // Resolving a tool future wakes the HTTP writer. Let it finish before closing its socket.
        server.stop(if (exchanges.get() == 0) 0 else DRAIN_SECONDS)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        exchanges.incrementAndGet()
        try {
            val serverName = wire.validate(exchange) ?: return
            if (serverName == DOOR_HOOK_SERVER) {
                exchange.requestBody.transferTo(OutputStream.nullOutputStream())
                val body = registry.invocation(exchange.requestURI.rawQuery)
                val status = if (body == null) HttpStatus.CONFLICT else HttpStatus.OK
                wire.send(exchange, status, body.orEmpty())
                return
            }
            val rawBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val msg = JsonScalars.objectOrNull(Json, rawBody)
            if (msg == null) {
                wire.send(exchange, HttpStatus.BAD_REQUEST, "")
            } else {
                dispatch(exchange, msg)
            }
        } finally {
            exchange.close()
            exchanges.decrementAndGet()
        }
    }

    private fun dispatch(exchange: HttpExchange, msg: JsonObject) {
        val rpcId = msg["id"]
        val method = JsonScalars.str(msg, "method").orEmpty()
        if (rpcId == null || rpcId is JsonNull) {
            wire.send(exchange, HttpStatus.ACCEPTED, "")
            return
        }
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        val response = when (method) {
            "initialize" -> DoorToolRpc.result(rpcId, DoorToolRpc.initialize(params))
            "ping" -> DoorToolRpc.result(rpcId, JsonObject(emptyMap()))
            "tools/list" -> DoorToolRpc.result(rpcId, DoorToolRpc.toolsList(toolsRef.get()))
            "tools/call" -> handleToolCall(rpcId, params)
            else -> DoorToolRpc.result(rpcId, JsonObject(emptyMap()))
        }
        wire.send(exchange, HttpStatus.OK, JsonWire.string(response))
    }

    private fun handleToolCall(rpcId: JsonElement, params: JsonObject): JsonObject {
        val name = JsonScalars.str(params, "name").orEmpty()
        if (!hasRegisteredTool(name)) {
            return refused(rpcId, "Tool '$name' is not registered for this chat turn")
        }
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val id = "toolu_${UUID.randomUUID().toString().replace("-", "").take(TOOL_ID_CHARS)}"
        val future = CompletableFuture<BridgedToolResult>()
        if (!registry.registerCall(id, name, args, future)) {
            return refused(rpcId, "No active chat turn to execute tool '$name'")
        }
        val result = awaitResult(id, future)
        return DoorToolRpc.result(rpcId, DoorToolRpc.toolContent(result.content, result.isError))
    }

    private fun refused(rpcId: JsonElement, reason: String): JsonObject =
        DoorToolRpc.result(rpcId, DoorToolRpc.toolContent(listOf(DoorToolRpc.text(reason)), isError = true))

    private fun awaitResult(id: String, future: CompletableFuture<BridgedToolResult>): BridgedToolResult = try {
        future.get(waitMs, TimeUnit.MILLISECONDS)
    } catch (failure: InterruptedException) {
        HandledFailures.record("antigravity.door_tool_bridge.await_interrupted", failure)
        expire(id, future, "tool execution interrupted")
    } catch (failure: TimeoutException) {
        HandledFailures.record("antigravity.door_tool_bridge.await_timeout", failure)
        expire(id, future, "timed out waiting for client tool result")
    } catch (failure: ExecutionException) {
        HandledFailures.record("antigravity.door_tool_bridge.await_execution", failure)
        expire(id, future, "tool execution failed")
    }

    private fun expire(
        id: String,
        future: CompletableFuture<BridgedToolResult>,
        reason: String,
    ): BridgedToolResult {
        registry.expire(id)?.let(abandoned::retire)
        // A callback that won the lock at the deadline already delivered its result.
        val failure = BridgedToolResult(id, listOf(DoorToolRpc.text(reason)), isError = true)
        return if (future.isCompletedExceptionally) failure else future.getNow(failure)
    }
}

/** Coordinates atomic prompt-mailbox ownership and pending tool futures under one in-memory monitor. */
private class PromptRegistry(private val hook: DoorSystemHook) {
    private val stateLock = Any()
    private var activePrompt: PromptMailbox? = null
    private var confirmation: CompletableDeferred<Unit>? = null
    private var waitingForHook: DoorToolJournal? = null
    private val pending = HashMap<String, PendingCall>()
    private var closed = false

    fun armContext(system: String?, history: String?, defer: Boolean) {
        synchronized(stateLock) {
            if (defer) {
                hook.defer(system, history)
            } else {
                // A callback may have arrived after the running prompt read its hook.
                // Apply its instructions before any newer update for this invocation.
                hook.releaseDeferred()
                hook.stage(system, history)
            }
        }
    }

    val contextReady: Boolean get() = synchronized(stateLock) { hook.complete }

    // Subscribe under the same lock as the last ACK so it cannot race past the reader.
    val pendingContext: Deferred<Unit>?
        get() = synchronized(stateLock) {
            if (hook.complete || canCarry()) return@synchronized null
            confirmation ?: CompletableDeferred<Unit>().also { confirmation = it }
        }

    fun invocation(query: String?): String? {
        val (body, ready) = synchronized(stateLock) {
            // Desktop may return parallel results separately. A hook cannot read half a batch.
            if (activePrompt?.desktop?.isNotEmpty() == true && !hook.complete) return null
            val response = hook.handle(query)
            if (!hook.complete) return response
            waitingForHook?.markMessagesSupplied()
            waitingForHook = null
            val signal = confirmation
            confirmation = null
            response to signal
        }
        ready?.complete(Unit)
        return body
    }

    fun openPrompt(): PromptMailbox? {
        val (mailbox, drained) = synchronized(stateLock) {
            if (closed) {
                null to emptyList()
            } else {
                val previous = activePrompt
                val oldEntries = if (previous != null) drainPromptLocked(previous) else emptyList()
                hook.beginInvocation()
                PromptMailbox().also { activePrompt = it } to oldEntries
            }
        }
        failFutures(drained, "replaced by new prompt")
        return mailbox
    }

    fun endPrompt(mailbox: PromptMailbox, reason: String) {
        val drained = synchronized(stateLock) { drainPromptLocked(mailbox) }
        failFutures(drained, reason)
    }

    // An exposed tool proves the opening context was acknowledged. Later, unissued
    // updates may follow a replacement. A partly issued hook still needs its ACK.
    private fun canCarry(): Boolean {
        val mailbox = activePrompt ?: return false
        val exposed = mailbox.desktop.isNotEmpty() || mailbox.callbacks.isNotEmpty()
        return exposed && hook.untouched
    }

    fun interrupt(mailbox: PromptMailbox): Boolean {
        val drained = synchronized(stateLock) {
            if (activePrompt !== mailbox) return false
            if (!hook.complete && !canCarry()) return false
            // A force during an HTTP pause supersedes the ACP prompt, not a tool already
            // running in Desktop. Its original future and callback IDs stay on this mailbox.
            mailbox.detached = mailbox.desktop.isNotEmpty()
            drainPromptLocked(mailbox, carry = !hook.complete, keepDesktop = mailbox.detached)
        }
        failFutures(drained, "superseded by the user")
        return true
    }

    fun registerCall(
        id: String,
        name: String,
        input: JsonObject,
        future: CompletableFuture<BridgedToolResult>,
    ): Boolean = synchronized(stateLock) {
        val prompt = activePrompt?.takeIf { it.open }
        if (closed || prompt == null) return@synchronized false
        pending[id] = PendingCall(prompt, future, name)
        // A parallel call may sit in the mailbox while Desktop adds instructions for the next
        // invocation. Until the outstanding result is released, calls still belong to the old batch.
        val confirmed = hook.complete || prompt.desktop.isNotEmpty()
        if (!prompt.tryEnqueue(BridgedToolCall(id, name, input, confirmed))) {
            pending.remove(id)
            return@synchronized false
        }
        true
    }

    fun offerToDesktop(mailbox: PromptMailbox, id: String): Boolean = synchronized(stateLock) {
        if (pending[id]?.owner !== mailbox) return@synchronized false
        mailbox.exposed.add(id)
        mailbox.desktop.add(id)
    }

    fun outstanding(mailbox: PromptMailbox): List<String> = synchronized(stateLock) {
        mailbox.desktop.toList()
    }

    /** A summary cannot take ownership of a partial batch or a pending action. */
    fun onlyReads(mailbox: PromptMailbox, ids: Set<String>): Boolean = synchronized(stateLock) {
        mailbox.desktop.toSet() == ids && pending.size == ids.size &&
            ids.all { pending[it]?.owner === mailbox && pending[it]?.name == READ_TRANSCRIPT }
    }

    fun matchesAll(mailbox: PromptMailbox, results: List<BridgedToolResult>): Boolean = synchronized(stateLock) {
        // A parallel follow-up may repeat previously answered IDs from this mailbox.
        val relevant = mailbox.desktop.isNotEmpty() || results.any { pending[it.toolUseId]?.owner === mailbox }
        relevant && results.isNotEmpty() &&
            results.all { it.toolUseId in mailbox.answered || pending[it.toolUseId]?.owner === mailbox }
    }

    fun isCallPending(mailbox: PromptMailbox, callId: String): Boolean = synchronized(stateLock) {
        pending[callId]?.owner === mailbox
    }

    private fun accepts(mailbox: PromptMailbox, results: List<BridgedToolResult>): Boolean {
        if (!mailbox.detached && activePrompt !== mailbox) return false
        if (!mailbox.open) return false
        if (mailbox.desktop.isEmpty()) return false
        return results.isNotEmpty() &&
            results.all { it.toolUseId in mailbox.desktop || it.toolUseId in mailbox.answered }
    }

    /** Timeout must not remove an ID between choosing the correction's recipient, making the
     * receipt durable and completing the call. Only this session's MCP handlers share the lock. */
    fun deliverResults(
        mailbox: PromptMailbox,
        ask: DoorAgyAsk,
        journal: DoorToolJournal,
        updateContext: Runnable,
    ): Boolean {
        synchronized(stateLock) {
            if (!accepts(mailbox, ask.trailingToolResults)) return false
            val callback = DoorDigests().of(ask.transcript.said)
            if (!mailbox.callbacks.add(callback)) return true
            updateContext.run()
            val results = ask.pendingResults(mailbox.desktop)
            if (ask.besideResults.isNotEmpty()) {
                journal.queue(ask.copy(latestUserContent = JsonArray(ask.besideResults)))
            }
            if (results.isEmpty()) return true
            journal.finish(results)
            finishBatch(mailbox, results, journal)
            return true
        }
    }

    private fun finishBatch(mailbox: PromptMailbox, results: List<BridgedToolResult>, journal: DoorToolJournal) {
        if (mailbox.detached) {
            supplyResults(mailbox, results)
            if (mailbox.desktop.isEmpty()) mailbox.closeChannel()
        } else if (results.size == mailbox.desktop.size) {
            // Publish the user steps before completing the MCP future. PreInvocation can run immediately.
            val users = journal.pendingUsers()
            hook.stage(users = users)
            if (users.isNotEmpty()) waitingForHook = journal
            supplyResults(mailbox, journal.withAttachments(results))
        } else {
            supplyResults(mailbox, results)
        }
    }

    /** The futures are private to the blocking MCP handlers. Commit under the same lock as expiry. */
    fun supplyResults(mailbox: PromptMailbox, results: List<BridgedToolResult>): Int = synchronized(stateLock) {
        if (!mailbox.detached && mailbox === activePrompt) hook.releaseDeferred()
        results.count { result ->
            val entry = pending[result.toolUseId]
            if (entry != null && entry.owner === mailbox) {
                pending.remove(result.toolUseId)
                mailbox.desktop.remove(result.toolUseId)
                mailbox.answered.add(result.toolUseId)
                entry.future.complete(result)
            } else {
                false
            }
        }
    }

    /** Only calls already exposed to Desktop can strand a paused HTTP turn. A local call, or a
     * newly arrived call that the reader has not forwarded yet, is not an outstanding callback. */
    fun expire(id: String): PromptMailbox? = synchronized(stateLock) {
        val mailbox = pending[id]?.owner ?: return@synchronized null
        // MCP's HTTP wait expired. Desktop still owes this callback and it is
        // the only stream that can display the replacement's answer.
        if (mailbox.detached) return@synchronized null
        pending.remove(id)
        if (!mailbox.desktop.remove(id) || mailbox.desktop.isNotEmpty()) return@synchronized null
        mailbox.closeChannel()
        mailbox
    }

    fun close(): Boolean {
        val drained = synchronized(stateLock) {
            if (closed) return@synchronized null
            closed = true
            activePrompt?.closeChannel()
            waitingForHook = null
            confirmation = null
            hook.retire()
            activePrompt = null
            val entries = pending.entries.map { it.key to it.value.future }
            pending.clear()
            entries
        } ?: return false
        failFutures(drained, "session closed")
        return true
    }

    private fun drainPromptLocked(
        mailbox: PromptMailbox,
        carry: Boolean = false,
        keepDesktop: Boolean = false,
    ): List<Pair<String, CompletableFuture<BridgedToolResult>>> {
        if (activePrompt === mailbox) {
            activePrompt = null
            if (!carry) waitingForHook = null
            confirmation = null
            hook.retire(carry)
        }
        if (!keepDesktop) mailbox.closeChannel()
        val drained = mutableListOf<Pair<String, CompletableFuture<BridgedToolResult>>>()
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (keepDesktop && entry.key in mailbox.desktop) continue
            if (entry.value.owner === mailbox) {
                drained += entry.key to entry.value.future
                iterator.remove()
            }
        }
        return drained
    }

    private fun failFutures(entries: List<Pair<String, CompletableFuture<BridgedToolResult>>>, reason: String) {
        for ((id, future) in entries) {
            future.complete(BridgedToolResult(id, listOf(DoorToolRpc.text(reason)), isError = true))
        }
    }

    private data class PendingCall(
        val owner: PromptMailbox,
        val future: CompletableFuture<BridgedToolResult>,
        val name: String,
    )
}

internal const val CHAT_MCP_SERVER: String = "chat"
internal const val CHAT_MCP_TOOL_PREFIX: String = "mcp_chat_"

// why: 256-bit random bearer token per loopback MCP bridge instance prevents local cross-process probing.
private const val DOOR_BRIDGE_TOKEN_BYTES = 32

// why: matches Anthropic's 24-hex-character `toolu_` identifier length expected by Desktop Chat.
private const val TOOL_ID_CHARS = 24

// why: bounds how long a paused loopback MCP tool call waits for Desktop Chat to return a tool_result.
private const val TOOL_WAIT_SECONDS = 300L

// why: a loopback writer can finish an acknowledged tool result without blocking shutdown indefinitely.
private const val DRAIN_SECONDS = 1
