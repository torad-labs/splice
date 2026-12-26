package splice.mods.run

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.mods.install.InstalledMod
import splice.mods.install.ModRefusal
import splice.mods.install.ModWithdrawn
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

// why: every outstanding handler may itself need one of Bun's 16 session calls.
internal const val MOD_REQUEST_CAPACITY = 16

// why: allow both startup and a handler to use their five seconds, plus pipe transit.
private const val MOD_REQUEST_MS = 12_000L

/** One pipe's request ids and replies. Taking a line never holds the monitor across a write or a suspension. */
internal class ModExchange(
    private val mod: InstalledMod,
    private val catalog: ModSurfaceCatalog,
    private val wake: SendChannel<Unit>,
) {
    private val sequence = AtomicLong()
    private val pending = LinkedHashMap<Long, Pending>()
    private var closed = false
    private val drained = CompletableDeferred<Unit>()

    @Volatile private var retiring = false

    @Volatile private var serving: ModSurface? = null
    val surface: ModSurface? get() = serving?.takeIf { !retiring && catalog.current(mod) }

    @Synchronized
    fun ready(loaded: ModLoad.Ready) {
        if (closed) return
        serving = ModSurface(mod, loaded, this)
        catalog.invalidate()
    }

    fun invalidate() {
        if (surface != null) catalog.invalidateRows()
    }

    suspend fun request(name: String, payload: JsonObject): JsonElement {
        currentCoroutineContext().ensureActive()
        val id = sequence.incrementAndGet()
        val message = buildJsonObject {
            put("type", "request")
            put("id", id)
            put("name", name)
            put("payload", payload)
        }
        val bytes = ModLine.encode(message) ?: throw ModRefusal("Mod ${mod.name}: $name exceeds the mod pipe limit.")
        val call = enqueue(id, name, bytes)
        try {
            wake.trySend(Unit)
            val reply = withTimeoutOrNull(MOD_REQUEST_MS) { call.answer.await() }
                ?: throw refused(name, "timed out")
            return value(name, reply)
        } finally {
            // Cancellation also withdraws a request that the writer has not picked up yet.
            val finished = synchronized(this) {
                pending.remove(id)
                retiring && pending.isEmpty()
            }
            if (finished) drained.complete(Unit)
        }
    }

    /** Withdraw handles now, but let even an accepted request still queued for the writer finish. */
    fun drain(): kotlinx.coroutines.Deferred<Unit> {
        val empty = synchronized(this) {
            retiring = true
            pending.isEmpty()
        }
        if (empty) drained.complete(Unit) else wake.trySend(Unit)
        return drained
    }

    @Synchronized
    private fun enqueue(id: Long, name: String, bytes: ByteArray): Pending {
        if (surface == null) throw withdrawn(name)
        if (pending.size >= MOD_REQUEST_CAPACITY) throw refused(name, "too many pending requests")
        return Pending(name, bytes).also { pending[id] = it }
    }

    fun write(stream: OutputStream): Boolean {
        val bytes = take() ?: return false
        ModLine.write(stream, bytes)
        return true
    }

    @Synchronized
    private fun take(): ByteArray? {
        if (pending.isEmpty()) return null
        if (!retiring && surface == null) return null
        return pending.values.firstNotNullOfOrNull(Pending::take)
    }

    fun result(line: JsonObject) {
        val id = JsonScalars.long(line, "id") ?: return
        val call = synchronized(this) { pending[id]?.takeIf { it.sent } }
        call?.answer?.complete(line)
    }

    private fun value(name: String, reply: JsonObject): JsonElement {
        if ("error" in reply) {
            val why = JsonScalars.strIfString(reply["error"]).take(MOD_DIAGNOSTIC_CHARS)
            val prefix = "Mod ${mod.name}: $name failed"
            throw ModRefusal(if (why.isBlank()) prefix else "$prefix: $why")
        }
        return reply["value"] ?: throw refused(name, "returned no result")
    }

    fun close() {
        val waiting = synchronized(this) {
            closed = true
            if (serving == null) return
            serving = null
            catalog.invalidate()
            pending.values.toList().also { pending.clear() }
        }
        waiting.forEach {
            // one the mod was handed may have run, so nothing may ask it again
            val why = if (it.sent) refused(it.name, "it stopped before it answered") else withdrawn(it.name)
            it.answer.completeExceptionally(why)
        }
    }

    private fun withdrawn(request: String) = ModWithdrawn("Mod ${mod.name}: $request: no longer running")

    private fun refused(request: String, why: String) =
        ModRefusal("Mod ${mod.name}: $request: $why", ModRefusal.Kind.CONFLICT)

    private class Pending(val name: String, bytes: ByteArray) {
        private var message: ByteArray? = bytes
        val answer = CompletableDeferred<JsonObject>()
        val sent: Boolean get() = message == null

        fun take(): ByteArray? = message.also { message = null }
    }
}
