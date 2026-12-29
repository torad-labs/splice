package splice.hub.relay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import splice.hub.front.Session
import splice.hub.handshake.Holder
import splice.hub.handshake.HolderPersistence
import splice.hub.holder.HolderControlWire
import splice.hub.holder.HolderPairProtocol
import splice.hub.holder.HolderProtocol
import splice.hub.http.HolderLink
import splice.hub.http.HolderOutputCapacity
import splice.hub.http.Rpc
import splice.hub.replace.GENERATION
import splice.hub.replace.SOCKET

internal data class ServerResponseState(
    var text: String? = null,
    var delivery: String? = null,
    var durable: Boolean = false,
    var retries: Int = 0,
    var utf8Bytes: Int = 0,
) {
    var recorded = false
    var sentOn: HolderLink? = null
}

internal data class ServerRequestOutstanding(
    val holder: Holder,
    val generation: String,
    val id: JsonElement?,
    var session: Session? = null,
    val response: ServerResponseState = ServerResponseState(),
) {
    val answering: Boolean get() = response.delivery != null
}

private data class PreparedResponse(
    val link: HolderLink,
    val control: HolderLink?,
    val reverse: String?,
    val text: String,
)

/** Validates the current holder links before a durable reverse response can leave the front. */
private class HolderReplyRoute(private val holder: Holder) {
    fun prepare(key: String, asked: ServerRequestOutstanding): PreparedResponse? {
        val response = asked.response.text ?: return null
        val link = holder.link ?: return null
        val text = if (link.recorded) HolderPairProtocol.response(key, response) else response
        var ready = attached(asked, link)
        if (ready) ready = link.accepts(text)
        val control = holder.control
        val reverse = asked.id?.let { id -> HolderControlWire.reverse(key, id) }
        if (ready) ready = controlReady(control, reverse)
        return if (ready) PreparedResponse(link, control, reverse, text) else null
    }

    private fun attached(asked: ServerRequestOutstanding, link: HolderLink): Boolean =
        holder.attestedGeneration == asked.generation && !link.negotiating && holder.settlementRecovery == null

    private fun controlReady(control: HolderLink?, reverse: String?): Boolean =
        !holder.settlementProtocol ||
            holder.link?.recorded == true && control?.let { link ->
                reverse?.takeIf { HolderProtocol.command(it) != null }?.let(link::accepts)
            } == true
}

internal class ServerRequestLedger(private val keys: RelayWireKeys = RelayWireKeys()) {
    val requests = HashMap<String, ServerRequestOutstanding>()
    private var retainedResponseBytes = 0L

    fun retain(holder: Holder, id: JsonElement): String? {
        if (requests.size >= MAX_RETAINED_REVERSE || retainedResponseBytes >= MAX_RETAINED_RESPONSE_BYTES) return null
        val generation = holder.generation ?: return null
        return keys.reverse()?.also { key ->
            requests[key] = ServerRequestOutstanding(holder, generation, id)
        }
    }

    fun reserveResponse(asked: ServerRequestOutstanding, text: String, utf8Bytes: Int): Boolean {
        if (retainedResponseBytes + utf8Bytes.toLong() > MAX_RETAINED_RESPONSE_BYTES) return false
        asked.response.text = text
        asked.response.utf8Bytes = utf8Bytes
        retainedResponseBytes += utf8Bytes.toLong()
        return true
    }

    fun bind(key: String, session: Session, persistence: HolderPersistence): Boolean {
        val asked = requests[key]?.takeUnless(ServerRequestOutstanding::answering) ?: return false
        val prior = asked.session
        asked.session = session
        if (persistence.checkpoint()) return true
        asked.session = prior
        return false
    }

    fun restore(
        saved: JsonObject?,
        holder: (String) -> Holder,
        sessions: Map<String, Session>,
    ) {
        require((saved?.size ?: 0) <= MAX_RETAINED_REVERSE) { "the persisted reverse ledger exceeds its item limit" }
        saved?.forEach { (key, value) ->
            val body = requireNotNull(value as? JsonObject) { "a persisted server request is not a JSON object" }
            val asked = restored(key, body, holder, sessions)
            requests[key] = asked
            retainedResponseBytes += asked.response.utf8Bytes.toLong()
            require(retainedResponseBytes <= MAX_RETAINED_RESPONSE_BYTES) {
                "the persisted reverse ledger exceeds its byte limit"
            }
        }
    }

    fun state(): JsonObject = JsonObject(requests.mapValues { (_, asked) -> record(asked) })

    fun current(key: String): ServerRequestOutstanding? =
        requests[key]?.takeIf { it.holder.generation == it.generation }

    fun forwarded(holder: Holder, id: JsonElement): Pair<String, Session>? =
        requests.entries.firstOrNull { (_, asked) ->
            asked.holder === holder &&
                asked.generation == holder.generation &&
                asked.id == id &&
                asked.session != null
        }?.let { (key, asked) -> key to requireNotNull(asked.session) }

    fun settles(key: String, asked: ServerRequestOutstanding, checkpoint: () -> Boolean): Boolean {
        val settled = requests[key] === asked &&
            asked.holder.generation == asked.generation &&
            asked.response.delivery == RESPONSE_WRITE_UNCERTAIN
        if (!settled) return false
        requests.remove(key)
        retainedResponseBytes -= asked.response.utf8Bytes.toLong()
        if (checkpoint()) return true
        requests[key] = asked
        retainedResponseBytes += asked.response.utf8Bytes.toLong()
        return false
    }

    fun removeGeneration(holder: Holder, generation: String) {
        requests.entries
            .filter { (_, asked) -> asked.holder === holder && asked.generation == generation }
            .forEach { (key, asked) ->
                requests.remove(key)
                retainedResponseBytes -= asked.response.utf8Bytes.toLong()
            }
    }

    private fun restored(
        key: String,
        body: JsonObject,
        holder: (String) -> Holder,
        sessions: Map<String, Session>,
    ): ServerRequestOutstanding {
        val socket = requireNotNull(Rpc.str(body, SOCKET)) { "a persisted server request names no holder socket" }
        val generation = requireNotNull(Rpc.str(body, GENERATION)) {
            "a persisted server request names no holder generation"
        }
        keys.retained(key)
        val response = Rpc.str(body, RESPONSE)
        return ServerRequestOutstanding(
            holder(socket),
            generation,
            body[RESPONSE_ID],
            Rpc.str(body, SESSION)?.let(sessions::get),
            ServerResponseState(
                response,
                delivery(body, response),
                response != null,
                Rpc.str(body, RESPONSE_RETRIES)?.toIntOrNull() ?: 0,
                response?.encodeToByteArray()?.size ?: 0,
            ).also { it.recorded = Rpc.bool(body, RESPONSE_RECORDED) == true },
        )
    }

    private fun record(asked: ServerRequestOutstanding): JsonObject = buildJsonObject {
        put(SOCKET, asked.holder.socket)
        put(GENERATION, asked.generation)
        asked.id?.let { put(RESPONSE_ID, it) }
        asked.session?.let { put(SESSION, it.id) }
        put(ANSWERING, asked.answering)
        put(RESPONSE_RECORDED, asked.response.recorded)
        asked.response.text?.let { put(RESPONSE, it) }
        asked.response.delivery?.let { put(RESPONSE_STATUS, it) }
        if (asked.response.retries != 0) put(RESPONSE_RETRIES, asked.response.retries)
    }

    private fun delivery(body: JsonObject, response: String?): String? = when {
        response == null -> {
            val status = Rpc.str(body, RESPONSE_STATUS)
            val answering = Rpc.bool(body, ANSWERING) == true
            if (status != null || answering) RESPONSE_LEGACY_UNCERTAIN else null
        }
        Rpc.str(body, RESPONSE_STATUS) == RESPONSE_PREPARED -> RESPONSE_PREPARED
        else -> RESPONSE_WRITE_UNCERTAIN
    }
}

internal class ServerRequestDelivery(
    private val ledger: ServerRequestLedger,
    private val persistence: HolderPersistence,
) {
    fun answer(session: Session, msg: JsonObject, id: JsonElement): Boolean? {
        val key = (id as? JsonPrimitive)?.contentOrNull ?: return null
        val asked = ledger.requests[key]?.takeIf { it.session === session } ?: return null
        return asked.id?.let { original ->
            val response = Rpc.with(msg, Rpc.ID, original)
            if (!asked.answering) {
                reply(key, response)
            } else if (prepared(key, asked, response)) {
                send(key, asked)
                true
            } else {
                false
            }
        }
    }

    fun retire(session: Session, reason: String) {
        ledger.requests
            .filterValues { it.session === session }
            .keys
            .forEach { key -> ledger.requests[key]?.id?.let { reply(key, Rpc.error(it, reason)) } }
    }

    fun reply(key: String, text: String): Boolean =
        ledger.current(key)?.takeIf { prepared(key, it, text) }?.let {
            send(key, it)
            true
        } == true

    /** A request never reaches a new client after restart; its exact holder id receives a durable recovery error. */
    fun recover() {
        ledger.requests.keys.forEach { key ->
            ledger.current(key)?.id?.let { id -> reply(key, Rpc.error(id, RECOVERY_INTERRUPTED)) }
        }
    }

    /** A live persistence failure is answered on the exact holder generation rather than waiting for another restart. */
    val interrupted: (String) -> Unit = { key ->
        ledger.current(key)?.id?.let { id -> reply(key, Rpc.error(id, DELIVERY_INTERRUPTED)) }
    }

    private fun prepared(
        key: String,
        asked: ServerRequestOutstanding,
        text: String,
    ): Boolean = when (asked.response.delivery) {
        null -> stage(key, asked, text)
        RESPONSE_PREPARED -> {
            if (!asked.response.durable) {
                asked.response.durable = persistence.checkpoint()
                if (!asked.response.durable) retried(asked)
            }
            asked.response.durable
        }
        else -> false
    }

    private fun stage(key: String, asked: ServerRequestOutstanding, text: String): Boolean {
        val utf8Bytes = text.encodeToByteArray().size
        val framedBytes = HolderPairProtocol.response(key, text).encodeToByteArray().size
        val admitted = HolderOutputCapacity.accepts(framedBytes) && ledger.reserveResponse(asked, text, utf8Bytes)
        if (!admitted) return false
        asked.response.delivery = RESPONSE_PREPARED
        asked.response.durable = persistence.checkpoint()
        if (!asked.response.durable) retried(asked)
        return asked.response.durable
    }

    fun send(key: String, asked: ServerRequestOutstanding) {
        preparedForSend(key, asked)?.let { prepared ->
            if (asked.holder.settlementProtocol) {
                sendRecorded(asked, prepared)
            } else {
                sendLegacy(asked, prepared)
            }
        }
    }

    private fun sendRecorded(asked: ServerRequestOutstanding, prepared: PreparedResponse) {
        val control = prepared.control
        if (control == null) {
            retried(asked)
            return
        }
        val reverse = prepared.reverse
        if (reverse == null) {
            retried(asked)
            return
        }
        if (!control.accepts(reverse)) {
            retried(asked)
            return
        }
        if (writing(asked) && !control.send(reverse)) retried(asked)
    }

    fun armed(key: String, asked: ServerRequestOutstanding) {
        val link = asked.holder.link ?: return
        val ready = asked.response.delivery == RESPONSE_WRITE_UNCERTAIN && asked.response.recorded &&
            asked.holder.attestedGeneration == asked.generation && link.recorded && asked.response.sentOn !== link
        if (ready) {
            asked.response.text?.let { text ->
                asked.response.sentOn = link
                if (!link.send(HolderPairProtocol.response(key, text))) retried(asked)
            }
        }
    }

    /** Legacy data is sent once. Socket flush cannot prove child-stdin consumption, so ownership stays uncertain. */
    private fun sendLegacy(asked: ServerRequestOutstanding, prepared: PreparedResponse) {
        if (writing(asked)) prepared.link.send(prepared.text)
    }

    private fun preparedForSend(key: String, asked: ServerRequestOutstanding): PreparedResponse? {
        val prepared = asked.takeIf { it.response.delivery == RESPONSE_PREPARED }
            ?.let { HolderReplyRoute(it.holder).prepare(key, it) }
        if (prepared == null) {
            retried(asked)
            return null
        }
        if (!asked.response.durable) asked.response.durable = persistence.checkpoint()
        return prepared.takeIf { asked.response.durable }.also { delivered ->
            if (delivered == null) retried(asked)
        }
    }

    /** A persisted write attempt may have reached the holder only partly, so only exact exit can settle it. */
    private fun writing(asked: ServerRequestOutstanding): Boolean {
        if (asked.response.delivery != RESPONSE_PREPARED) return false
        val prior = asked.response.recorded
        asked.response.recorded = asked.holder.link?.recorded == true
        asked.response.delivery = RESPONSE_WRITE_UNCERTAIN
        if (persistence.checkpoint()) {
            asked.holder.reverseResponseRetries = asked.response.retries
            return true
        }
        asked.response.delivery = RESPONSE_PREPARED
        asked.response.recorded = prior
        retried(asked)
        return false
    }

    private fun retried(asked: ServerRequestOutstanding) {
        asked.response.retries = (asked.response.retries + 1).coerceAtMost(RESPONSE_RETRY_LIMIT)
        asked.holder.reverseResponseRetries = asked.response.retries
        persistence.changed()
        if (asked.response.retries < RESPONSE_RETRY_LIMIT) {
            asked.holder.scheduleReverseResponseRetry?.invoke(asked.generation)
        }
    }

    /** An explicit metadata refusal proves this response was not armed, unlike silence or a disconnect. */
    fun notArmed(asked: ServerRequestOutstanding) {
        val response = asked.response
        val recordedUnsent = response.recorded && response.sentOn == null
        if (!recordedUnsent || response.delivery != RESPONSE_WRITE_UNCERTAIN) return
        response.delivery = RESPONSE_PREPARED
        if (!persistence.checkpoint()) response.delivery = RESPONSE_WRITE_UNCERTAIN
        retried(asked)
    }
}

private const val RECOVERY_INTERRUPTED = "the front restarted before this server request could reach its client"
private const val DELIVERY_INTERRUPTED = "the front could not durably retain this server request"
private const val RESPONSE_ID = "response_id"
private const val SESSION = "session"
private const val ANSWERING = "answering"
private const val RESPONSE = "response"
private const val RESPONSE_STATUS = "response_status"
private const val RESPONSE_RETRIES = "response_retries"
private const val RESPONSE_RECORDED = "response_recorded"
private const val RESPONSE_RETRY_LIMIT = 3
internal const val MAX_RETAINED_REVERSE = 256
internal const val MAX_RETAINED_RESPONSE_BYTES = 16L * 1024 * 1024
internal const val RESPONSE_PREPARED = "prepared"
internal const val RESPONSE_WRITE_UNCERTAIN = "write_uncertain"
private const val RESPONSE_LEGACY_UNCERTAIN = "legacy_write_uncertain"
