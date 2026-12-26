package splice.mods.events

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.JsonObject
import splice.core.model.PublishedRates
import splice.head.observe.ObservedCredentials
import splice.launch.LaunchNotice
import splice.mods.handover.ModDelivery
import splice.mods.install.ModRefusal
import splice.mods.run.ModEvent
import splice.mods.run.ModEventProjection
import splice.mods.run.ModListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val TAGGED_REQUEST: String = "request.tagged"

public data class RequestAnnotations(public val session: String, public val tags: JsonObject)

/** One management-key grant for the next local launch of an already living process. Never restored or handed over. */
internal class ModRequestTags {
    private val runs = ConcurrentHashMap<Long, TagGrant>()
    private val publicModels by lazy { PublishedRates.shippedModelIds() }

    public fun arm(pid: Long, listener: ModListener, annotations: RequestAnnotations) {
        val daemon = ProcessHandle.current()
        val user = daemon.info().user()
        val process = ProcessHandle.of(pid)
            .filter { pid > 1 && it != daemon && it.isAlive }
            .filter { user.isPresent && it.info().user() == user }
            .orElseThrow { ModRefusal("name a live launcher owned by the daemon's OS user") }
        val grant = TagGrant(process, listener, annotations, publicModels)
        if (runs.putIfAbsent(pid, grant) != null) {
            throw ModRefusal("this process already has a pending or active grant", ModRefusal.Kind.CONFLICT)
        }
        process.onExit().thenRun { retire(pid, grant) }
    }

    public fun claim(launch: LaunchNotice): String? {
        val pid = launch.pid ?: return null
        val grant = runs[pid] ?: return null
        val proof = grant.claim(launch)
        if (proof == null) retire(pid, grant)
        return proof
    }

    public fun forTurn(launch: LaunchNotice?, session: String?, credentials: ObservedCredentials?): TagGrant? {
        val pid = launch?.pid ?: return null
        return runs[pid]?.takeIf { it.proved(launch.owner, session, credentials) }
    }

    public suspend fun disable(pid: Long, name: String) {
        val grant = runs[pid]?.takeIf { it.listener.mod == name }
            ?: throw ModRefusal("no request tag grant for this mod and process", ModRefusal.Kind.MISSING)
        retire(pid, grant)?.await()
    }

    public fun unbind(listener: ModListener) {
        runs.forEach { (pid, grant) -> if (grant.listener == listener) retire(pid, grant) }
    }

    private fun retire(pid: Long, grant: TagGrant): Deferred<Unit>? {
        // Keep the revoked grant visible to every disable caller until the host acknowledges its last write.
        val writing = grant.revoke()
        if (writing == null) runs.remove(pid, grant) else writing.invokeOnCompletion { runs.remove(pid, grant) }
        return writing
    }
}

/**
 * The regular bounded pipe carries tickets, not a second stream. Disabling discards their projections together,
 * and a control caller waits for any one event already released to the Bun handler. No I/O on the turn path.
 */
internal class TagGrant(
    private val process: ProcessHandle,
    public val listener: ModListener,
    annotations: RequestAnnotations,
    public val models: Set<String>,
) {
    private val pending = mutableMapOf<Ticket, ModEvent>()
    private var writing: CompletableDeferred<Unit>? = null
    private var owner: String? = null
    private var token: String? = null

    @Volatile private var authorized: RequestAnnotations? = annotations
    public val tags: JsonObject? get() = authorized?.tags

    @Synchronized
    public fun claim(launch: LaunchNotice): String? {
        if (owner != null || authorized == null) return null
        if (!process.isAlive || launch.settings.modsOff.suppresses(listener.mod)) return null
        owner = launch.owner
        return UUID.randomUUID().toString().also { token = it }
    }

    @Synchronized
    public fun proved(launch: String, session: String?, credentials: ObservedCredentials?): Boolean {
        val expected = token ?: return false
        if (!process.isAlive) return false
        return owner == launch && session != null && session == authorized?.session &&
            credentials?.provesLaunch(expected, session) == true
    }

    @Synchronized
    public fun send(payload: JsonObject) {
        if (authorized == null) return
        val ticket = Ticket()
        pending[ticket] = ModEvent(TAGGED_REQUEST, null, payload)
        val event = ModEvent(TAGGED_REQUEST, null, JsonObject(emptyMap()), ticket)
        listener.pipe.offer(ModDelivery(event, only = listener.mod))
    }

    @Synchronized
    public fun revoke(): Deferred<Unit>? {
        authorized = null
        token = null
        owner = null
        pending.clear()
        return writing
    }

    private inner class Ticket : ModEventProjection {
        private var released = false

        override fun invoke(): ModEvent? = synchronized(this@TagGrant) {
            pending.remove(this)?.also {
                released = true
                writing = CompletableDeferred()
            }
        }

        override fun done() {
            synchronized(this@TagGrant) {
                pending.remove(this)
                if (released) {
                    writing?.complete(Unit)
                    writing = null
                }
            }
        }
    }
}
